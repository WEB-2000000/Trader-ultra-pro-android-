#include "unified_kernel.hpp"
#include "entry_gates.hpp"
#include "neon_math.hpp"

#include <cmath>
#include <cstring>
#include <ctime>

namespace sovereign {

namespace {

inline uint64_t monotonic_now_ns() noexcept {
    struct timespec ts {};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint64_t>(ts.tv_sec) * 1'000'000'000ULL +
           static_cast<uint64_t>(ts.tv_nsec);
}

constexpr double DEFAULT_TICK_SIZES[N_ACTIVE] = {
    0.01, 0.01, 0.01, 0.001, 0.01, 0.0001, 0.0001, 0.01, 0.001, 0.0001
};
constexpr double DEFAULT_STEP_SIZES[N_ACTIVE] = {
    0.00001, 0.0001, 0.01, 0.1, 0.001, 0.01, 0.1, 0.01, 0.01, 0.1
};
constexpr float PI_F = 3.14159265358979323846f;

} // namespace

UnifiedKernel::UnifiedKernel(double initial_capital_usdt) noexcept {
    simd::enable_arm64_ftz();
    reset(initial_capital_usdt);
}

void UnifiedKernel::reset(double initial_capital_usdt) noexcept {
    std::memset(&state_, 0, sizeof(state_));
    state_.initial_capital_usdt = initial_capital_usdt;
    state_.free_usdt = initial_capital_usdt;
    state_.locked_usdt = 0.0;
    state_.realized_pnl_usdt = 0.0;
    state_.peak_equity_usdt = initial_capital_usdt;
    state_.max_slots = (initial_capital_usdt >= TWO_SLOT_EQUITY_USDT) ? 2 : 1;
    state_.h_flow_global = 0.65f;
    state_.paper_trading = 1;
    state_.engine_halted = 0;
    state_.force_trade_mode = 0;
    state_.warmup_active = 0;
    state_.next_order_nonce = 1ULL;
    state_.state_tick_seq = 1ULL;

    for (int32_t i = 0; i < N_PAD; ++i) {
        state_.tick_size[i] = (i < N_ACTIVE) ? DEFAULT_TICK_SIZES[i] : 0.01;
        state_.step_size[i] = (i < N_ACTIVE) ? DEFAULT_STEP_SIZES[i] : 0.01;
        state_.min_notional[i] = MIN_NOTIONAL_USDT;

        state_.kf_d0[i] = 1.5f;
        state_.kf_d1[i] = 4.0f;
        state_.kf_u[i] = 0.0f;
        state_.r_base_mx[i] = 1.2f;
        state_.r_base_bn[i] = 0.8f;

        state_.ema_qty_bid[i] = 10.0f;
        state_.ema_qty_ask[i] = 10.0f;
        state_.mean_w_mx[i] = 0.25f;
        state_.kappa_crit[i] = 0.85f;
        state_.vpin_bucket_target[i] = VPIN_SUB_BUCKET_USDT;
        state_.vpin_ema_vol[i] = VPIN_SUB_BUCKET_USDT;
        state_.ew_var_t[i] = 0.01f;
        state_.ew_var_d[i] = 0.01f;
        state_.ew_var_s[i] = 0.50f;
        state_.phi_ou[i] = 0.85f;
        state_.t_exit_s[i] = 15.0f;
        state_.p_hat_tox[i] = 0.15f;
        state_.atr_bps[i] = 1.5f;

        // Deterministic Rademacher sketch Omega in {-1, +1}
        uint32_t rng = 0x9E3779B9U ^ static_cast<uint32_t>(i * 2654435761U + 17U);
        for (int32_t c = 0; c < RSVD_K; ++c) {
            rng ^= (rng << 13);
            rng ^= (rng >> 17);
            rng ^= (rng << 5);
            state_.omega_rademacher[i][c] = (rng & 1U) ? 1.0f : -1.0f;
        }
    }

    // Initialize sparse hub-and-spoke U_r orthonormal seed
    for (int32_t r = 0; r < RSVD_R; ++r) {
        state_.lambda_r[r] = 0.5f - 0.1f * static_cast<float>(r);
        for (int32_t i = 0; i < N_ACTIVE; ++i) {
            state_.u_r[r][i] = std::cos(static_cast<float>((r + 1) * (i + 1)) * 0.41f) * 0.316f;
        }
    }

    // Initialize Compact PULSE Bayesian predictor prior weights & diagonal covariances
    for (int32_t l = 0; l < PULSE_DELL; ++l) {
        state_.nu_out[l] = (l % 2 == 0) ? 0.15f : -0.10f;
        state_.sigma_out[l][l] = 0.25f;
        for (int32_t m = 0; m < PULSE_M; ++m) {
            const uint32_t h = static_cast<uint32_t>((l + 1) * 31 + (m + 1) * 17);
            state_.psi_0[l][m] = (static_cast<float>(h % 19U) - 9.0f) * 0.025f;
        }
        for (int32_t d = 0; d < PULSE_D; ++d) {
            state_.a_proj[l][d] = ((l + d) % 3 == 0) ? 0.12f : -0.06f;
        }
    }
    for (int32_t d = 0; d < PULSE_D; ++d) {
        state_.mu_sub[d] = 0.0f;
        state_.gamma_sub[d][d] = 0.25f;
    }

    state_.hot_hist.reset();
    state_.snap_hist.reset();
    state_.ring.reset();
}

void UnifiedKernel::set_engine_flags(bool halted, bool paper_trading, bool force_trade, bool warmup_active) noexcept {
    state_.engine_halted = halted ? 1 : 0;
    state_.paper_trading = paper_trading ? 1 : 0;
    state_.force_trade_mode = force_trade ? 1 : 0;
    state_.warmup_active = warmup_active ? 1 : 0;
    if (halted) {
        for (int32_t i = 0; i < N_ACTIVE; ++i) {
            if (state_.paper_trading != 0) {
                const double rel = std::fmin(state_.locked_usdt, state_.active_bid_reserved_usdt[i]);
                if (rel > 0.0) {
                    state_.locked_usdt = std::fmax(0.0, state_.locked_usdt - rel);
                    state_.free_usdt += rel;
                }
                state_.active_bid_reserved_usdt[i] = 0.0;
                state_.active_bid_px[i] = 0.0;
                state_.own_bid_px[i] = 0.0;
                state_.own_bid_qty[i] = 0.0;
                state_.exec_bid_px[i] = 0.0;
                state_.bid_order_state[i] = ORDER_EVICTED;
                state_.bid_order_qty[i] = 0.0;
                state_.bid_order_filled[i] = 0.0;
                state_.bid_state_tick_id[i] = state_.state_tick_seq++;
            } else if (state_.bid_order_state[i] == ORDER_OPEN ||
                       state_.bid_order_state[i] == ORDER_PARTIALLY_FILLED ||
                       state_.bid_order_state[i] == ORDER_PENDING_NEW) {
                state_.bid_order_state[i] = ORDER_PENDING_CANCEL;
                state_.bid_state_tick_id[i] = state_.state_tick_seq++;
                state_.exec_bid_px[i] = 0.0;
            }
        }
    }
}

void UnifiedKernel::reset_circuit_breaker() noexcept {
    state_.circuit_breaker_triggered = 0;
    state_.cb_breach_count = 0;
    state_.cb_first_breach_ns = 0;
    const double eq = state_.equity_usdt();
    if (std::isfinite(eq) && eq > 0.0) state_.peak_equity_usdt = eq;
}

void UnifiedKernel::set_symbol_rules(int32_t sym, double tick_size, double step_size, double min_notional) noexcept {
    if (sym < 0 || sym >= N_ACTIVE) return;
    if (std::isfinite(tick_size) && tick_size > 0.0) state_.tick_size[sym] = tick_size;
    if (std::isfinite(step_size) && step_size > 0.0) state_.step_size[sym] = step_size;
    if (std::isfinite(min_notional) && min_notional > 0.0) state_.min_notional[sym] = min_notional;
}

void UnifiedKernel::set_own_order(int32_t sym, double bid_px, double bid_qty, double ask_px, double ask_qty) noexcept {
    if (sym < 0 || sym >= N_ACTIVE) return;
    const double safe_bpx = (std::isfinite(bid_px) && bid_px > 0.0) ? bid_px : 0.0;
    const double safe_bqty = (std::isfinite(bid_qty) && bid_qty > 0.0) ? bid_qty : 0.0;
    const double safe_apx = (std::isfinite(ask_px) && ask_px > 0.0) ? ask_px : 0.0;
    const double safe_aqty = (std::isfinite(ask_qty) && ask_qty > 0.0) ? ask_qty : 0.0;

    state_.own_bid_px[sym] = safe_bpx;
    state_.own_bid_qty[sym] = safe_bqty;
    state_.own_ask_px[sym] = safe_apx;
    state_.own_ask_qty[sym] = safe_aqty;
    state_.active_bid_px[sym] = (safe_bqty > 0.0 && safe_bpx > 0.0) ? safe_bpx : 0.0;
    state_.active_ask_px[sym] = (safe_aqty > 0.0 && safe_apx > 0.0) ? safe_apx : 0.0;

    if (state_.active_bid_px[sym] > 0.0) {
        if (state_.bid_order_state[sym] == ORDER_NONE ||
            state_.bid_order_state[sym] == ORDER_EVICTED ||
            state_.bid_order_state[sym] == ORDER_FILLED) {
            state_.bid_order_state[sym] = ORDER_OPEN;
            state_.bid_order_nonce[sym] = state_.next_order_nonce++;
            state_.bid_order_filled[sym] = 0.0;
            state_.total_orders_placed += 1ULL;
        }
        state_.bid_order_qty[sym] = safe_bqty;
        state_.bid_state_tick_id[sym] = state_.state_tick_seq++;
        const double target_res = safe_bpx * safe_bqty;
        const double delta = target_res - state_.active_bid_reserved_usdt[sym];
        if (delta > 1e-12) {
            const double move = std::fmin(delta, state_.free_usdt);
            state_.free_usdt = std::fmax(0.0, state_.free_usdt - move);
            state_.locked_usdt += move;
            state_.active_bid_reserved_usdt[sym] += move;
        } else if (delta < -1e-12) {
            const double rel = std::fmin(-delta, state_.locked_usdt);
            state_.locked_usdt = std::fmax(0.0, state_.locked_usdt - rel);
            state_.free_usdt += rel;
            state_.active_bid_reserved_usdt[sym] = std::fmax(0.0, state_.active_bid_reserved_usdt[sym] - rel);
        }
    } else {
        const double rel = std::fmin(state_.locked_usdt, state_.active_bid_reserved_usdt[sym]);
        if (rel > 0.0) {
            state_.locked_usdt = std::fmax(0.0, state_.locked_usdt - rel);
            state_.free_usdt += rel;
        }
        state_.active_bid_reserved_usdt[sym] = 0.0;
        state_.bid_order_state[sym] = ORDER_NONE;
        state_.bid_order_qty[sym] = 0.0;
        state_.bid_order_filled[sym] = 0.0;
        state_.bid_pending_cancel_ns[sym] = 0;
        state_.bid_state_tick_id[sym] = state_.state_tick_seq++;
    }

    if (state_.active_ask_px[sym] > 0.0) {
        if (state_.ask_order_state[sym] == ORDER_NONE ||
            state_.ask_order_state[sym] == ORDER_EVICTED ||
            state_.ask_order_state[sym] == ORDER_FILLED) {
            state_.ask_order_state[sym] = ORDER_OPEN;
            state_.ask_order_nonce[sym] = state_.next_order_nonce++;
            state_.ask_order_filled[sym] = 0.0;
            state_.total_orders_placed += 1ULL;
        }
        state_.ask_order_qty[sym] = safe_aqty;
        state_.ask_state_tick_id[sym] = state_.state_tick_seq++;
    } else {
        state_.ask_order_state[sym] = ORDER_NONE;
        state_.ask_order_qty[sym] = 0.0;
        state_.ask_order_filled[sym] = 0.0;
        state_.ask_pending_cancel_ns[sym] = 0;
        state_.ask_state_tick_id[sym] = state_.state_tick_seq++;
    }
}

void UnifiedKernel::sync_account_balances(double free_usdt, double locked_usdt) noexcept {
    if (!std::isfinite(free_usdt) || !std::isfinite(locked_usdt) || free_usdt < 0.0 || locked_usdt < 0.0) {
        return;
    }
    state_.free_usdt = free_usdt;
    state_.locked_usdt = locked_usdt;
}

bool UnifiedKernel::reconcile_position_ssot(
    double free_usdt,
    double locked_usdt,
    int32_t sym,
    double inv_qty,
    double inv_cost_usdt,
    int64_t now_ns
) noexcept {
    if (sym < 0 || sym >= N_ACTIVE ||
        !std::isfinite(free_usdt) || !std::isfinite(locked_usdt) ||
        !std::isfinite(inv_qty) || !std::isfinite(inv_cost_usdt) ||
        free_usdt < 0.0 || locked_usdt < 0.0 || inv_qty < 0.0 || inv_cost_usdt < 0.0) {
        return false;
    }
    state_.free_usdt = free_usdt;
    state_.locked_usdt = locked_usdt;

    if (inv_qty > 1e-12) {
        const double prev_qty = state_.inv_qty[sym];
        const double entry_px = (inv_cost_usdt > 0.0)
            ? (inv_cost_usdt / inv_qty)
            : (state_.inv_entry_px[sym] > 0.0 ? state_.inv_entry_px[sym] : state_.best_bid[sym]);
        state_.inv_qty[sym] = inv_qty;
        state_.inv_cost_usdt[sym] = inv_cost_usdt;
        if (std::isfinite(entry_px) && entry_px > 0.0) {
            state_.inv_entry_px[sym] = entry_px;
            state_.peak_since_fill_px[sym] = std::fmax(state_.peak_since_fill_px[sym], entry_px);
        }
        if (prev_qty <= 1e-12 || state_.inv_opened_ns[sym] <= 0) {
            state_.inv_opened_ns[sym] = now_ns;
        }
    } else {
        state_.inv_qty[sym] = 0.0;
        state_.inv_cost_usdt[sym] = 0.0;
        state_.inv_entry_px[sym] = 0.0;
        state_.inv_opened_ns[sym] = 0;
        state_.peak_since_fill_px[sym] = 0.0;
        state_.reprice_ask_ns[sym] = 0;
    }

    const double eq = state_.equity_usdt();
    if (eq > state_.peak_equity_usdt) {
        state_.peak_equity_usdt = eq;
    }
    state_.max_slots = (eq >= TWO_SLOT_EQUITY_USDT) ? 2 : 1;
    if (state_.circuit_breaker_triggered == 0 && state_.peak_equity_usdt > 0.0 && eq > 0.0) {
        const double dd = (state_.peak_equity_usdt - eq) / state_.peak_equity_usdt;
        if (dd < CIRCUIT_BREAKER_DD_RATIO) {
            state_.cb_breach_count = 0;
            state_.cb_first_breach_ns = 0;
        }
    }
    return true;
}

void UnifiedKernel::on_external_order_cancel(int32_t sym) noexcept {
    if (sym < 0 || sym >= N_ACTIVE) return;
    const double rel = std::fmin(state_.locked_usdt, state_.active_bid_reserved_usdt[sym]);
    if (rel > 0.0) {
        state_.locked_usdt = std::fmax(0.0, state_.locked_usdt - rel);
        state_.free_usdt += rel;
    }
    state_.active_bid_reserved_usdt[sym] = 0.0;
    state_.active_bid_px[sym] = 0.0;
    state_.active_bid_ts_ns[sym] = 0;
    state_.own_bid_px[sym] = 0.0;
    state_.own_bid_qty[sym] = 0.0;
    state_.exec_bid_px[sym] = 0.0;
    state_.bid_order_qty[sym] = 0.0;
    state_.bid_order_filled[sym] = 0.0;
    state_.bid_pending_cancel_ns[sym] = 0;
    state_.bid_order_state[sym] = ORDER_EVICTED;
    state_.bid_state_tick_id[sym] = state_.state_tick_seq++;
}

void UnifiedKernel::on_binance_book(
    int32_t sym,
    double bid_px,
    double bid_qty,
    double ask_px,
    double ask_qty,
    int64_t now_ns
) noexcept {
    if (sym < 0 || sym >= N_ACTIVE) return;
    const bool is_tier1 = (sym == 0 || sym == 1);
    if (!std::isfinite(bid_px) || !std::isfinite(ask_px) ||
        !std::isfinite(bid_qty) || !std::isfinite(ask_qty) ||
        bid_px <= 0.0 || ask_px <= 0.0 || bid_px > ask_px ||
        (!is_tier1 && bid_px >= ask_px) ||
        bid_qty < 0.0 || ask_qty < 0.0) {
        return;
    }

    const uint64_t t0 = monotonic_now_ns();
    state_.lead_bid[sym] = bid_px;
    state_.lead_ask[sym] = ask_px;
    state_.lead_bid_qty[sym] = bid_qty;
    state_.lead_ask_qty[sym] = ask_qty;
    state_.lead_valid[sym] = 1;
    state_.last_bn_ns[sym] = now_ns;

    if (!std::isfinite(state_.anchor_price[sym]) || state_.anchor_price[sym] <= 0.0) {
        state_.anchor_price[sym] = 0.5 * (bid_px + ask_px);
    }
    const double anchor = state_.anchor_price[sym];
    const double qty_sum = bid_qty + ask_qty;
    const double micro_bn = (qty_sum > 1e-9)
        ? (bid_px * ask_qty + ask_px * bid_qty) / qty_sum
        : 0.5 * (bid_px + ask_px);
    if (!std::isfinite(micro_bn) || anchor <= 0.0) return;
    state_.micro_bn_px[sym] = micro_bn;
    state_.micro_bn_bps[sym] = simd::flush_subnormal_f32(static_cast<float>(((micro_bn - anchor) / anchor) * 1e4));

    // Advance Binance Hawkes state & decay
    const int64_t prev_ns = state_.last_hawkes_ns[sym];
    const float dt_s = (prev_ns > 0 && now_ns > prev_ns)
        ? simd::clampf(static_cast<float>(now_ns - prev_ns) * 1e-9f, 1e-4f, 1.0f)
        : 0.005f;
    state_.e_bn[sym] = simd::flush_subnormal_f32(state_.e_bn[sym] * simd::exp_pade_neg(cfg_.beta_bn * dt_s));

    if (state_.book_valid[sym]) {
        const float raw_basis = state_.micro_bn_bps[sym] - state_.micro_mx_bps[sym];
        state_.basis_ema_bps[sym] = simd::flush_subnormal_f32(0.05f * raw_basis + 0.95f * state_.basis_ema_bps[sym]);
        state_.lead_delta_bps[sym] = state_.micro_bn_bps[sym] - state_.basis_ema_bps[sym] - state_.micro_mx_bps[sym];

        const EntryGateRegime entry_reg = classify_entry_regime(state_.regime[sym], state_.phi_ou[sym]);
        float eff_floor = 0.0f;
        const bool now_lead_ok = evaluate_ranging_lead_entry_gate_f32(
            entry_reg,
            state_.lead_delta_bps[sym],
            state_.vpin[sym],
            state_.ofi_norm[sym],
            &eff_floor
        );
        state_.effective_lead_floor_bps[sym] = eff_floor;
        state_.last_eval_lead_delta_bps[sym] = state_.lead_delta_bps[sym];
        state_.last_eval_lead_floor_bps[sym] = eff_floor;
        if (state_.reject_code[sym] == REJECT_LEAD_NOT_POSITIVE && now_lead_ok) {
            state_.reject_code[sym] = REJECT_NONE;
        }
    }

    const uint64_t t1 = monotonic_now_ns();
    const uint64_t dt_ns = (t1 >= t0) ? (t1 - t0) : 0ULL;
    state_.last_micro_ns = dt_ns;
    state_.last_hot_total_ns = state_.last_parse_ns + dt_ns;
    state_.hot_hist.record_ns(dt_ns);
    state_.total_ticks += 1ULL;
}

void UnifiedKernel::stage0_rg1_prefilter(
    int32_t sym,
    double raw_bid_px,
    double raw_bid_qty,
    double raw_ask_px,
    double raw_ask_qty,
    int64_t now_ns
) noexcept {
    // RG-1 Crossed-Book / Corrupt-Frame immediate guard
    const bool is_tier1_book = (sym == 0 || sym == 1);
    if (!std::isfinite(raw_bid_px) || !std::isfinite(raw_ask_px) ||
        !std::isfinite(raw_bid_qty) || !std::isfinite(raw_ask_qty) ||
        raw_bid_qty < 0.0 || raw_ask_qty < 0.0 ||
        raw_bid_px <= 0.0 || raw_ask_px <= 0.0 ||
        raw_bid_px > raw_ask_px || (!is_tier1_book && raw_bid_px >= raw_ask_px)) {
        state_.crossed_book[sym] = 1;
        state_.resync_required[sym] = 1;
        state_.crossed_shield_count += 1ULL;
        state_.exec_bid_px[sym] = 0.0;
        return;
    }
    state_.crossed_book[sym] = 0;

    // RG-1 Own-Order Depth Stripping (breaks endogenous feedback loop)
    const double half_tick = 0.5 * state_.tick_size[sym];
    float ext_bid_qty = (state_.own_bid_qty[sym] > 0.0 &&
                         std::fabs(raw_bid_px - state_.own_bid_px[sym]) < half_tick)
        ? std::fmax(0.0f, static_cast<float>(raw_bid_qty - state_.own_bid_qty[sym]))
        : static_cast<float>(raw_bid_qty);

    float ext_ask_qty = (state_.inv_qty[sym] > 0.0 && state_.own_ask_qty[sym] > 0.0 &&
                         std::fabs(raw_ask_px - state_.own_ask_px[sym]) < half_tick)
        ? std::fmax(0.0f, static_cast<float>(raw_ask_qty - state_.own_ask_qty[sym]))
        : static_cast<float>(raw_ask_qty);

    ext_bid_qty = simd::flush_subnormal_f32(ext_bid_qty);
    ext_ask_qty = simd::flush_subnormal_f32(ext_ask_qty);

    const float prev_b = state_.best_bid_qty[sym] > 0.0 ? static_cast<float>(state_.best_bid_qty[sym]) : ext_bid_qty;
    const float prev_a = state_.best_ask_qty[sym] > 0.0 ? static_cast<float>(state_.best_ask_qty[sym]) : ext_ask_qty;
    const double prev_bid_px = state_.best_bid[sym];
    const double prev_ask_px = state_.best_ask[sym];

    const int64_t prev_ns = state_.last_mx_ns[sym];
    const float dt_s = (prev_ns > 0 && now_ns > prev_ns)
        ? simd::clampf(static_cast<float>(now_ns - prev_ns) * 1e-9f, 1e-4f, 1.0f)
        : 0.005f;

    // Winsorized & Age-Weighted Depth
    state_.ema_qty_bid[sym] = std::fmax(1e-4f, 0.05f * ext_bid_qty + 0.95f * state_.ema_qty_bid[sym]);
    state_.ema_qty_ask[sym] = std::fmax(1e-4f, 0.05f * ext_ask_qty + 0.95f * state_.ema_qty_ask[sym]);

    if (ext_bid_qty > cfg_.k_cap * state_.ema_qty_bid[sym]) {
        state_.dt_stable_bid_s[sym] = 0.0f;
    } else {
        state_.dt_stable_bid_s[sym] = std::fmin(5.0f, state_.dt_stable_bid_s[sym] + dt_s);
    }
    if (ext_ask_qty > cfg_.k_cap * state_.ema_qty_ask[sym]) {
        state_.dt_stable_ask_s[sym] = 0.0f;
    } else {
        state_.dt_stable_ask_s[sym] = std::fmin(5.0f, state_.dt_stable_ask_s[sym] + dt_s);
    }

    const float age_w_bid = 1.0f - simd::exp_pade_neg(state_.dt_stable_bid_s[sym] / cfg_.tau_spoof_s);
    const float age_w_ask = 1.0f - simd::exp_pade_neg(state_.dt_stable_ask_s[sym] / cfg_.tau_spoof_s);

    const float q_clean_bid = simd::flush_subnormal_f32(std::fmin(ext_bid_qty, cfg_.k_cap * state_.ema_qty_bid[sym]) * age_w_bid);
    const float q_clean_ask = simd::flush_subnormal_f32(std::fmin(ext_ask_qty, cfg_.k_cap * state_.ema_qty_ask[sym]) * age_w_ask);

    // Hybrid Float64 price anchor & clean Stoikov microprice offset (in bps from anchor)
    const double mid = 0.5 * (raw_bid_px + raw_ask_px);
    if (state_.anchor_price[sym] <= 0.0) {
        state_.anchor_price[sym] = mid;
    } else if (std::fabs(mid - state_.anchor_price[sym]) / state_.anchor_price[sym] > 0.02) {
        const float shift_bps = static_cast<float>(((mid - state_.anchor_price[sym]) / state_.anchor_price[sym]) * 1e4);
        state_.anchor_price[sym] = mid;
        state_.kf_x_bps[sym] -= shift_bps;
        state_.prev_epoch_x[sym] -= shift_bps;
        state_.front_prev_x[sym] -= shift_bps;
        state_.ou_mean_x[sym] -= shift_bps;
    }

    const double anchor = state_.anchor_price[sym];
    const float qb_eff = q_clean_bid + 1e-6f;
    const float qa_eff = q_clean_ask + 1e-6f;
    const double micro_px = (raw_bid_px * static_cast<double>(qa_eff) +
                             raw_ask_px * static_cast<double>(qb_eff)) /
                            static_cast<double>(qb_eff + qa_eff);

    state_.micro_mx_px[sym] = micro_px;
    state_.prev_micro_mx_bps[sym] = state_.micro_mx_bps[sym];
    state_.micro_mx_bps[sym] = simd::flush_subnormal_f32(static_cast<float>(((micro_px - anchor) / anchor) * 1e4));
    state_.spread_bps[sym] = (mid > 0.0) ? static_cast<float>(((raw_ask_px - raw_bid_px) / mid) * 1e4) : 0.0f;

    if (state_.lead_valid[sym] && (now_ns - state_.last_bn_ns[sym]) <= 1'500'000'000LL) {
        const float raw_basis = state_.micro_bn_bps[sym] - state_.micro_mx_bps[sym];
        state_.basis_ema_bps[sym] = simd::flush_subnormal_f32(0.02f * raw_basis + 0.98f * state_.basis_ema_bps[sym]);
        state_.lead_delta_bps[sym] = state_.micro_bn_bps[sym] - state_.basis_ema_bps[sym] - state_.micro_mx_bps[sym];
    } else {
        state_.basis_ema_bps[sym] *= 0.995f;
        state_.lead_delta_bps[sym] = 0.0f;
    }

    // Continuous hybrid volume clock target ($50 sub-buckets x 20 = $1,000 window)
    state_.vpin_bucket_target[sym] = VPIN_SUB_BUCKET_USDT;

    // External Cont-OFI & Book Erosion (Wall-clock dt-EMA: alpha = 1 - exp(-dt_s / 0.40s))
    const int64_t prev_ofi_t = state_.prev_ofi_ns[sym];
    const float dt_ofi_s = (prev_ofi_t > 0 && now_ns > prev_ofi_t)
        ? simd::clampf(static_cast<float>(now_ns - prev_ofi_t) * 1e-9f, 1e-4f, 5.0f)
        : dt_s;
    state_.prev_ofi_ns[sym] = now_ns;
    const float alpha_ofi = simd::clampf(1.0f - simd::exp_pade_neg(dt_ofi_s / 0.40f), 1e-5f, 1.0f);

    const double cur_fair_px = (std::isfinite(micro_px) && micro_px > 0.0) ? micro_px : mid;
    if (state_.prev_fair_px[sym] > 0.0 && cur_fair_px > 0.0) {
        const float move_bps = static_cast<float>(
            (std::fabs(cur_fair_px - state_.prev_fair_px[sym]) / state_.prev_fair_px[sym]) * 1e4
        );
        const int64_t prev_atr_t = state_.last_atr_ns[sym];
        const float dt_atr_s = (prev_atr_t > 0 && now_ns > prev_atr_t)
            ? simd::clampf(static_cast<float>(now_ns - prev_atr_t) * 1e-9f, 1e-4f, 5.0f)
            : dt_s;
        state_.last_atr_ns[sym] = now_ns;
        const float alpha_atr = simd::clampf(1.0f - simd::exp_pade_neg(dt_atr_s / 15.0f), 1e-5f, 1.0f);
        const float raw_atr = (state_.atr_bps[sym] > 0.0f)
            ? (alpha_atr * move_bps + (1.0f - alpha_atr) * state_.atr_bps[sym])
            : std::fmax(1.5f, move_bps);
        state_.atr_bps[sym] = simd::clampf(raw_atr, 0.5f, 150.0f);
    } else if (state_.atr_bps[sym] <= 0.0f) {
        state_.atr_bps[sym] = 1.5f;
    }
    state_.prev_fair_px[sym] = cur_fair_px;

    const float db = (raw_bid_px > prev_bid_px) ? ext_bid_qty
                   : (raw_bid_px < prev_bid_px) ? -prev_b
                                                : (ext_bid_qty - prev_b);
    const float da = (raw_ask_px < prev_ask_px) ? ext_ask_qty
                   : (raw_ask_px > prev_ask_px) ? -prev_a
                                                : (ext_ask_qty - prev_a);
    const float ofi_raw = db - da;
    const float norm_denom = state_.ema_qty_bid[sym] + state_.ema_qty_ask[sym] + 1e-4f;
    const float instant_ofi = simd::clampf(ofi_raw / norm_denom, -2.0f, 2.0f);
    state_.ofi_norm[sym] = simd::flush_subnormal_f32(alpha_ofi * instant_ofi + (1.0f - alpha_ofi) * state_.ofi_norm[sym]);
    state_.queue_imb[sym] = simd::clampf((q_clean_bid - q_clean_ask) / (q_clean_bid + q_clean_ask + 1e-4f), -1.0f, 1.0f);
    state_.d_erode[sym] = simd::flush_subnormal_f32(std::fmax(0.0f, -db / (state_.ema_qty_bid[sym] + 1e-4f)));

    state_.best_bid[sym] = raw_bid_px;
    state_.best_ask[sym] = raw_ask_px;
    state_.best_bid_qty[sym] = static_cast<double>(ext_bid_qty);
    state_.best_ask_qty[sym] = static_cast<double>(ext_ask_qty);
    state_.prev_raw_bid_qty[sym] = ext_bid_qty;
    state_.prev_raw_ask_qty[sym] = ext_ask_qty;
    state_.book_valid[sym] = 1;
}

void UnifiedKernel::stage1_bierman_kalman(
    int32_t sym,
    float dt_s,
    float y_mx_bps,
    float y_bn_bps,
    bool has_bn,
    bool bn_shock,
    float r_eff_override
) noexcept {
    if (!std::isfinite(y_mx_bps)) return;
    const float safe_dt_s = std::isfinite(dt_s) ? simd::clampf(dt_s, 1e-4f, 1.0f) : 0.005f;
    const bool safe_has_bn = has_bn && std::isfinite(y_bn_bps);
    float q_acc = cfg_.q_acc_base;
    const float x_prev = std::isfinite(state_.kf_x_bps[sym]) ? state_.kf_x_bps[sym] : y_mx_bps;
    const float v_prev = std::isfinite(state_.kf_vel_bps[sym]) ? state_.kf_vel_bps[sym] : 0.0f;
    const float x_pred = x_prev + v_prev * safe_dt_s;
    const float v_pred = v_prev;

    const float nu_mx = y_mx_bps - x_pred;
    const float nu_bn = safe_has_bn ? (y_bn_bps - x_pred) : 0.0f;

    float d0 = std::isfinite(state_.kf_d0[sym]) ? std::fmax(1e-6f, state_.kf_d0[sym]) : 1.5f;
    float d1 = std::isfinite(state_.kf_d1[sym]) ? std::fmax(1e-6f, state_.kf_d1[sym]) : 4.0f;
    float u = std::isfinite(state_.kf_u[sym]) ? simd::clampf(state_.kf_u[sym], -50.0f, 50.0f) : 0.0f;

    // Preliminary predicted p00 for shock detection
    const float d1_pre = d1 + q_acc * safe_dt_s;
    const float u_pre = ((u + safe_dt_s) * d1 + 0.5f * q_acc * safe_dt_s * safe_dt_s) / d1_pre;
    const float mid_pre = u + 0.5f * safe_dt_s;
    const float d0_pre = d0 + (q_acc * d1 * safe_dt_s * (mid_pre * mid_pre + (safe_dt_s * safe_dt_s) / 12.0f) +
                               (q_acc * q_acc * safe_dt_s * safe_dt_s * safe_dt_s * safe_dt_s) / 12.0f) / d1_pre;
    const float p00_pre = d0_pre + u_pre * u_pre * d1_pre;

    float r_eff = (std::isfinite(r_eff_override) && r_eff_override > 0.0f)
        ? std::fmax(1e-6f, r_eff_override)
        : std::fmax(1e-6f, state_.r_base_mx[sym]);
    bool skip_mx = false;

    if (safe_has_bn && r_eff_override <= 0.0f) {
        const float denom = std::sqrt(std::fmax(1e-6f, p00_pre + state_.r_base_mx[sym] + state_.r_base_bn[sym]));
        const float d_spoof = std::fabs(nu_mx - nu_bn) / denom;
        const float z_bn = std::fabs(nu_bn) / std::sqrt(std::fmax(1e-6f, p00_pre + state_.r_base_bn[sym]));

        if (!std::isfinite(d_spoof) || d_spoof > cfg_.z_max) {
            skip_mx = true;
        } else if (d_spoof > cfg_.z_hub) {
            r_eff = state_.r_base_mx[sym] * (d_spoof / cfg_.z_hub) *
                    simd::exp_pade(cfg_.eta_spoof * (d_spoof - cfg_.z_hub));
            if (!std::isfinite(r_eff) || r_eff < 1e-6f) r_eff = 1e9f;
        }
        if (std::isfinite(z_bn) && (bn_shock || (z_bn > cfg_.z_bn_shock && d_spoof <= cfg_.z_hub))) {
            q_acc *= std::fmin(25.0f, z_bn * z_bn);
        }
    }

    // Subtraction-Free Time-Update (Predict over safe_dt_s, ZERO subtractions, guaranteed > 0)
    const float d1_m = d1 + q_acc * safe_dt_s;
    const float u_m = ((u + safe_dt_s) * d1 + 0.5f * q_acc * safe_dt_s * safe_dt_s) / d1_m;
    const float mid_term = u + 0.5f * safe_dt_s;
    const float dt2 = safe_dt_s * safe_dt_s;
    const float d0_m = d0 + (q_acc * d1 * safe_dt_s * (mid_term * mid_term + dt2 / 12.0f) +
                             (q_acc * q_acc * dt2 * dt2) / 12.0f) / d1_m;
    const float p00_m = d0_m + u_m * u_m * d1_m;
    const float p01_m = u_m * d1_m;

    if (skip_mx) {
        // Skip corrupted MEXC print; propagate positive UDU^T prediction and use Binance lead if fresh
        state_.kf_x_bps[sym] = simd::flush_subnormal_f32(simd::clampf(x_pred, -5000.0f, 5000.0f));
        state_.kf_vel_bps[sym] = simd::flush_subnormal_f32(simd::clampf(v_pred, -1000.0f, 1000.0f));
        state_.kf_d0[sym] = std::isfinite(d0_m) ? std::fmax(1e-7f, d0_m) : 1.5f;
        state_.kf_d1[sym] = std::isfinite(d1_m) ? std::fmax(1e-7f, d1_m) : 4.0f;
        state_.kf_u[sym] = std::isfinite(u_m) ? simd::clampf(u_m, -50.0f, 50.0f) : 0.0f;
        return;
    }

    // Measurement Update (Bierman UDU^T for H = [1, 0], ZERO subtractions, ZERO sqrt)
    const float alpha0 = std::fmax(1e-6f, r_eff + d0_m);
    const float alpha1 = std::fmax(1e-6f, alpha0 + u_m * u_m * d1_m);
    const float k0 = p00_m / alpha1;
    const float k1 = p01_m / alpha1;
    const float r_ratio = r_eff / alpha0;

    state_.kf_x_bps[sym] = simd::flush_subnormal_f32(simd::clampf(x_pred + k0 * nu_mx, -5000.0f, 5000.0f));
    state_.kf_vel_bps[sym] = simd::flush_subnormal_f32(simd::clampf(v_pred + k1 * nu_mx, -1000.0f, 1000.0f));
    state_.kf_d0[sym] = std::isfinite(d0_m * r_ratio) ? std::fmax(1e-12f, d0_m * r_ratio) : 1.5f;
    state_.kf_d1[sym] = std::isfinite(d1_m * (alpha0 / alpha1)) ? std::fmax(1e-12f, d1_m * (alpha0 / alpha1)) : 4.0f;
    state_.kf_u[sym] = std::isfinite(u_m * r_ratio) ? simd::clampf(u_m * r_ratio, -50.0f, 50.0f) : 0.0f;

    // Accumulate into Ping-Pong Front Epoch Buffer
    state_.front_dp[sym] += (state_.kf_x_bps[sym] - state_.front_prev_x[sym]);
    state_.front_prev_x[sym] = state_.kf_x_bps[sym];
    state_.front_ofi[sym] += state_.ofi_norm[sym];
    state_.front_ticks[sym] += 1;
}

void UnifiedKernel::force_r_eff_test_step(int32_t sym, float y_mx_bps, float dt_s, float r_eff_override) noexcept {
    if (sym < 0 || sym >= N_ACTIVE) return;
    stage1_bierman_kalman(sym, dt_s, y_mx_bps, 0.0f, false, false, r_eff_override);
}

void UnifiedKernel::stage2_hot_graph_coherence(int32_t sym) noexcept {
    // Hot path (~40 FMA ops in L1 cache): project current OFI vector onto ZOH top-r=4 eigenvectors U_r
    alignas(64) float x_ofi[N_PAD]{};
    float norm2_x = 0.0f;
    for (int32_t i = 0; i < N_ACTIVE; ++i) {
        const float val = -state_.ofi_norm[i];
        x_ofi[i] = val;
        norm2_x += val * val;
    }

    float proj_energy = 0.0f;
    for (int32_t j = 0; j < RSVD_R; ++j) {
        const float zj = simd::dot_16(state_.u_r[j], x_ofi);
        proj_energy += state_.lambda_r[j] * zj * zj;
    }
    state_.c_graph[sym] = simd::clampf(
        0.5f * (1.0f + proj_energy / (norm2_x + 1e-6f)),
        0.0f,
        1.0f
    );
}

void UnifiedKernel::jacobi_sym_8x8(float a[RSVD_K][RSVD_K], float v[RSVD_K][RSVD_K], float evals[RSVD_K]) noexcept {
    for (int32_t i = 0; i < RSVD_K; ++i) {
        for (int32_t j = 0; j < RSVD_K; ++j) {
            v[i][j] = (i == j) ? 1.0f : 0.0f;
        }
    }
    // Fixed 3 sweeps over 8x8 symmetric matrix (~84 rotations, fast snapshot convergence)
    for (int32_t sweep = 0; sweep < 3; ++sweep) {
        for (int32_t p = 0; p < RSVD_K - 1; ++p) {
            for (int32_t q = p + 1; q < RSVD_K; ++q) {
                const float apq = a[p][q];
                if (!std::isfinite(apq) || std::fabs(apq) < 1e-7f) continue;
                const float tau = (a[q][q] - a[p][p]) / (2.0f * apq);
                const float rad = std::sqrt(1.0f + tau * tau);
                const float denom_t = std::fabs(tau) + rad;
                if (!std::isfinite(denom_t) || denom_t < 1e-9f) continue;
                const float t = (tau >= 0.0f) ? (1.0f / denom_t) : (-1.0f / denom_t);
                const float c = 1.0f / std::sqrt(1.0f + t * t);
                const float s = t * c;

                const float app = a[p][p];
                const float aqq = a[q][q];
                a[p][p] = app - t * apq;
                a[q][q] = aqq + t * apq;
                a[p][q] = 0.0f;
                a[q][p] = 0.0f;

                for (int32_t r = 0; r < RSVD_K; ++r) {
                    if (r != p && r != q) {
                        const float arp = a[r][p];
                        const float arq = a[r][q];
                        a[r][p] = c * arp - s * arq;
                        a[p][r] = a[r][p];
                        a[r][q] = s * arp + c * arq;
                        a[q][r] = a[r][q];
                    }
                    const float vrp = v[r][p];
                    const float vrq = v[r][q];
                    v[r][p] = c * vrp - s * vrq;
                    v[r][q] = s * vrp + c * vrq;
                }
            }
        }
    }
    for (int32_t i = 0; i < RSVD_K; ++i) {
        evals[i] = a[i][i];
    }
}

void UnifiedKernel::stage2_snapshot_rsvd() noexcept {
    // 1. Freeze/swap Ping-Pong buffers (RG-2 ZOH synchronization)
    for (int32_t i = 0; i < N_ACTIVE; ++i) {
        state_.back_dp[i] = state_.front_dp[i];
        state_.back_ofi[i] = (state_.front_ticks[i] > 0)
            ? (state_.front_ofi[i] / static_cast<float>(state_.front_ticks[i]))
            : state_.ofi_norm[i];
        state_.front_dp[i] = 0.0f;
        state_.front_ofi[i] = 0.0f;
        state_.front_ticks[i] = 0;
    }

    // 2. Update sparse hub-and-spoke Signed Directed Graph H_adj & magnetic Hermitian-real M_mat = I - L_norm
    // Hub indices: 0 (BTC), 1 (ETH), 2 (SOL), plus direct anti-symmetric lead coupling
    float deg[N_ACTIVE]{};
    for (int32_t u = 0; u < N_ACTIVE; ++u) {
        for (int32_t v = 0; v < N_ACTIVE; ++v) {
            if (u == v) {
                state_.h_adj[u][v] = 0.0f;
                continue;
            }
            const bool is_edge = (u <= 2 || v <= 2 || ((u + 1) % N_ACTIVE == v) || ((v + 1) % N_ACTIVE == u));
            if (!is_edge) {
                state_.h_adj[u][v] = 0.0f;
                continue;
            }
            const float co = state_.back_ofi[u] * state_.back_ofi[v] +
                             0.15f * state_.back_dp[u] * state_.back_dp[v];
            const float lead_asym = 0.20f * (state_.kf_vel_bps[u] - state_.kf_vel_bps[v]);
            const float raw_w = 0.15f * co + 0.05f * lead_asym;
            const float w = simd::clampf(raw_w, -1.0f, 1.0f);
            state_.h_adj[u][v] = std::isfinite(state_.h_adj[u][v])
                ? (0.25f * w + 0.75f * state_.h_adj[u][v])
                : w;
            deg[u] += std::fabs(state_.h_adj[u][v]);
        }
    }

    for (int32_t u = 0; u < N_ACTIVE; ++u) {
        for (int32_t v = 0; v < N_ACTIVE; ++v) {
            if (u == v) {
                state_.m_mat[u][v] = 1.0f;
            } else {
                const float a_uv = state_.h_adj[u][v];
                const float a_vu = state_.h_adj[v][u];
                const float sym_w = 0.5f * (a_uv + a_vu);
                const float phase = simd::cos_small_f32(2.0f * PI_F * cfg_.q_mag * (a_uv - a_vu));
                const float norm = std::sqrt(std::fmax(1e-8f, (deg[u] + 1e-4f) * (deg[v] + 1e-4f)));
                const float mv = (sym_w * phase) / norm;
                state_.m_mat[u][v] = std::isfinite(mv) ? mv : 0.0f;
            }
        }
    }

    // 3. Randomized SVD with q = 1 subspace iteration (r=4, p=4, k=8, zero dynamic alloc)
    alignas(64) float q_mat[N_ACTIVE][RSVD_K]{};
    alignas(64) float z_mat[N_ACTIVE][RSVD_K]{};

    // Y0 = M * Omega
    for (int32_t i = 0; i < N_ACTIVE; ++i) {
        for (int32_t c = 0; c < RSVD_K; ++c) {
            float acc = 0.0f;
            for (int32_t j = 0; j < N_ACTIVE; ++j) {
                acc += state_.m_mat[i][j] * state_.omega_rademacher[j][c];
            }
            q_mat[i][c] = acc;
        }
    }

    // Modified Gram-Schmidt QR
    auto mgs_qr = [](float q[N_ACTIVE][RSVD_K]) noexcept {
        for (int32_t c = 0; c < RSVD_K; ++c) {
            for (int32_t prev = 0; prev < c; ++prev) {
                float dot = 0.0f;
                for (int32_t i = 0; i < N_ACTIVE; ++i) dot += q[i][prev] * q[i][c];
                for (int32_t i = 0; i < N_ACTIVE; ++i) q[i][c] -= dot * q[i][prev];
            }
            float norm2 = 0.0f;
            for (int32_t i = 0; i < N_ACTIVE; ++i) norm2 += q[i][c] * q[i][c];
            const float inv_n = (norm2 > 1e-10f) ? (1.0f / std::sqrt(norm2)) : 0.0f;
            for (int32_t i = 0; i < N_ACTIVE; ++i) q[i][c] *= inv_n;
        }
    };
    mgs_qr(q_mat);

    // q = 1 subspace power iteration: Z = M^T * Q, Y1 = M * Z
    for (int32_t i = 0; i < N_ACTIVE; ++i) {
        for (int32_t c = 0; c < RSVD_K; ++c) {
            float acc = 0.0f;
            for (int32_t j = 0; j < N_ACTIVE; ++j) {
                acc += state_.m_mat[j][i] * q_mat[j][c];
            }
            z_mat[i][c] = acc;
        }
    }
    for (int32_t i = 0; i < N_ACTIVE; ++i) {
        for (int32_t c = 0; c < RSVD_K; ++c) {
            float acc = 0.0f;
            for (int32_t j = 0; j < N_ACTIVE; ++j) {
                acc += state_.m_mat[i][j] * z_mat[j][c];
            }
            q_mat[i][c] = acc;
        }
    }
    mgs_qr(q_mat);

    // Projected 8x8 symmetric matrix B = Q^T * M * Q
    for (int32_t i = 0; i < N_ACTIVE; ++i) {
        for (int32_t c = 0; c < RSVD_K; ++c) {
            float acc = 0.0f;
            for (int32_t j = 0; j < N_ACTIVE; ++j) acc += state_.m_mat[i][j] * q_mat[j][c];
            z_mat[i][c] = acc;
        }
    }
    float b_sym[RSVD_K][RSVD_K]{};
    for (int32_t a = 0; a < RSVD_K; ++a) {
        for (int32_t b = a; b < RSVD_K; ++b) {
            float acc = 0.0f;
            for (int32_t i = 0; i < N_ACTIVE; ++i) acc += q_mat[i][a] * z_mat[i][b];
            b_sym[a][b] = acc;
            b_sym[b][a] = acc;
        }
    }

    float v_eig[RSVD_K][RSVD_K]{};
    float evals[RSVD_K]{};
    jacobi_sym_8x8(b_sym, v_eig, evals);

    // Select top RSVD_R = 4 eigenvalues
    int32_t order[RSVD_K]{0, 1, 2, 3, 4, 5, 6, 7};
    for (int32_t i = 0; i < RSVD_K - 1; ++i) {
        for (int32_t j = i + 1; j < RSVD_K; ++j) {
            if (evals[order[j]] > evals[order[i]]) {
                const int32_t tmp = order[i];
                order[i] = order[j];
                order[j] = tmp;
            }
        }
    }

    for (int32_t r = 0; r < RSVD_R; ++r) {
        const int32_t col = order[r];
        state_.lambda_r[r] = simd::clampf(evals[col], -1.0f, 2.0f);
        for (int32_t i = 0; i < N_ACTIVE; ++i) {
            float u_val = 0.0f;
            for (int32_t c = 0; c < RSVD_K; ++c) {
                u_val += q_mat[i][c] * v_eig[c][col];
            }
            state_.u_r[r][i] = std::isfinite(u_val) ? u_val : 0.0f;
        }
    }
}

void UnifiedKernel::stage3_hawkes_vpin_schmitt(int32_t sym, int64_t now_ns) noexcept {
    const int64_t prev_ns = state_.last_hawkes_ns[sym];
    const float dt_s = (prev_ns > 0 && now_ns > prev_ns)
        ? simd::clampf(static_cast<float>(now_ns - prev_ns) * 1e-9f, 1e-4f, 1.0f)
        : 0.005f;
    state_.last_hawkes_ns[sym] = now_ns;

    // NEON 4-lane vectorized Hawkes exponential decay across SoA slice containing sym
    const int32_t base_lane = (sym / 4) * 4;
    simd::decay_4_lanes(state_.e_mx, cfg_.beta_mx, dt_s, base_lane);
    simd::decay_4_lanes(state_.e_bn, cfg_.beta_bn, dt_s, base_lane);

    // Downward shock mark: w_k = max(0, -d_micro_bps)/sigma_tick + zeta * max(0, -ofi_norm)
    const float d_micro = state_.micro_mx_bps[sym] - state_.prev_micro_mx_bps[sym];
    const float raw_wk = std::fmax(0.0f, -d_micro) / std::fmax(1e-4f, cfg_.sigma_tick_bps) +
                         cfg_.zeta_ofi * std::fmax(0.0f, -state_.ofi_norm[sym]);
    const float w_k = std::isfinite(raw_wk) ? raw_wk : 0.0f;
    if (w_k > 0.0f) {
        state_.e_mx[sym] = std::fmin(50.0f, state_.e_mx[sym] + cfg_.alpha_mx * w_k);
        state_.mean_w_mx[sym] = 0.05f * w_k + 0.95f * state_.mean_w_mx[sym];
    }

    const float n_br = simd::clampf(cfg_.alpha_mx * state_.mean_w_mx[sym] / std::fmax(1e-4f, cfg_.beta_mx), 0.0f, 0.95f);
    const float kappa_crit = std::fmax(0.05f, 1.0f - n_br);
    const float kappa_net = std::fmax(1e-5f, cfg_.beta_mx - n_br * cfg_.beta_mx);
    const float lam_inf = cfg_.mu0 / kappa_crit;
    state_.kappa_crit[sym] = kappa_crit;

    const float tau_lat_s = simd::clampf(
        static_cast<float>(state_.hot_hist.p99_us()) * 1e-6f +
        state_.feed_jitter_s +
        static_cast<float>(state_.last_snap_us) * 1e-6f,
        0.0f, 0.50f);
    const float h_hor = std::fmax(1e-3f, std::fmax(cfg_.tau_cxl_s, tau_lat_s) + cfg_.tau_snap_s + cfg_.delta_l_s);
    const float int_self = (1.0f - simd::exp_pade_neg(kappa_net * h_hor)) / kappa_net;

    // Closed-form cross-excitation integral WITH mandatory L'Hôpital resonance guard
    float int_cross = 0.0f;
    if (std::fabs(kappa_net - cfg_.beta_bn) < 1e-4f) {
        const float term = (1.0f - simd::exp_pade_neg(kappa_net * h_hor)) / kappa_net;
        int_cross = (term - h_hor * simd::exp_pade_neg(kappa_net * h_hor)) / kappa_net;
    } else {
        const float t_k = (1.0f - simd::exp_pade_neg(kappa_net * h_hor)) / kappa_net;
        const float t_b = (1.0f - simd::exp_pade_neg(cfg_.beta_bn * h_hor)) / cfg_.beta_bn;
        int_cross = (t_k - t_b) / (cfg_.beta_bn - kappa_net);
    }
    if (!std::isfinite(int_cross) || int_cross < 0.0f) int_cross = 0.0f;

    const float lambda_tox = std::fmax(0.0f,
        lam_inf * h_hor +
        state_.e_mx[sym] * int_self +
        cfg_.alpha_bn * state_.e_bn[sym] * int_cross
    );
    state_.p_whale[sym] = simd::clampf(1.0f - simd::exp_pade_neg(lambda_tox), 0.0f, 1.0f);

    // Quiet-period VPIN relaxation when no MEXC trades arrive for > 2s (preserves explicit test states with last_vpin_ns == 0)
    if (state_.last_vpin_ns[sym] > 0LL && now_ns > state_.last_vpin_ns[sym] &&
        (now_ns - state_.last_vpin_ns[sym]) > 2'000'000'000LL) {
        const float quiet_target = std::fmin(state_.vpin[sym], 0.35f);
        const float a_q = simd::clampf(1.0f - simd::exp_pade_neg(dt_s / 6.0f), 0.0f, 0.25f);
        state_.vpin_smooth[sym] = simd::flush_subnormal_f32(
            state_.vpin_smooth[sym] + a_q * (quiet_target - state_.vpin_smooth[sym])
        );
        state_.vpin[sym] = simd::flush_subnormal_f32(
            state_.vpin[sym] + a_q * (quiet_target - state_.vpin[sym])
        );
    }

    // Combine Hawkes p_whale with smoothed VPIN
    const float vpin_eff = state_.vpin_smooth[sym];
    const float t_raw = simd::clampf(cfg_.omega_h * state_.p_whale[sym] + (1.0f - cfg_.omega_h) * vpin_eff, 0.0f, 1.0f);

    // RG-3 Time-Normalized Exponentially-Weighted Welford variance (tau = 2.0s)
    const int64_t prev_w_ns = state_.last_welford_ns[sym];
    const float dt_w_s = (prev_w_ns > 0 && now_ns > prev_w_ns)
        ? simd::clampf(static_cast<float>(now_ns - prev_w_ns) * 1e-9f, 1e-4f, 5.0f)
        : dt_s;
    state_.last_welford_ns[sym] = now_ns;
    const float a = simd::clampf(1.0f - simd::exp_pade_neg(dt_w_s / 2.0f), 1e-4f, 0.25f);
    const float delta_t = t_raw - state_.ew_mu_t[sym];
    state_.ew_mu_t[sym] = std::isfinite(delta_t) ? (state_.ew_mu_t[sym] + a * delta_t) : state_.ew_mu_t[sym];
    state_.ew_var_t[sym] = std::isfinite(delta_t)
        ? std::fmax(0.0f, (1.0f - a) * (state_.ew_var_t[sym] + a * delta_t * delta_t))
        : 0.01f;

    const float d_er = std::isfinite(state_.d_erode[sym]) ? state_.d_erode[sym] : 0.0f;
    const float delta_d = d_er - state_.ew_mu_d[sym];
    state_.ew_mu_d[sym] = std::isfinite(delta_d) ? (state_.ew_mu_d[sym] + a * delta_d) : state_.ew_mu_d[sym];
    state_.ew_var_d[sym] = std::isfinite(delta_d)
        ? std::fmax(0.0f, (1.0f - a) * (state_.ew_var_d[sym] + a * delta_d * delta_d))
        : 0.01f;

    const float sig_t = std::fmax(std::sqrt(std::fmax(0.0f, state_.ew_var_t[sym])), cfg_.sig_min_floor);
    const float sig_d = std::fmax(std::sqrt(std::fmax(0.0f, state_.ew_var_d[sym])), cfg_.sig_min_floor);

    const float z_t = (t_raw - state_.ew_mu_t[sym]) / sig_t;
    const float z_d = (d_er - state_.ew_mu_d[sym]) / sig_d;
    const float prev_s = std::isfinite(state_.s_t[sym]) ? state_.s_t[sym] : 0.0f;
    state_.prev_s_t[sym] = prev_s;
    const float s_now = simd::clampf(std::fmax(z_t, z_d), -10.0f, 20.0f);
    state_.s_t[sym] = s_now;

    const float delta_s = s_now - state_.ew_mu_s[sym];
    state_.ew_mu_s[sym] += a * delta_s;
    state_.ew_var_s[sym] = std::fmax(0.0f, (1.0f - a) * (state_.ew_var_s[sym] + a * delta_s * delta_s));
    const float sig_s = std::fmax(std::sqrt(std::fmax(0.0f, state_.ew_var_s[sym])), 0.25f);

    // RG-3 Rising-edge persistence factor pi_real
    const float pi_real = (s_now > prev_s)
        ? (state_.c_graph[sym] * (1.0f - kappa_crit))
        : 0.0f;
    state_.pi_real[sym] = pi_real;

    // Maintain 300ms dwell timer on smoothed VPIN >= 0.65
    if (vpin_eff >= 0.65f) {
        if (state_.vpin_high_since_ns[sym] == 0LL) {
            state_.vpin_high_since_ns[sym] = now_ns;
        }
    } else {
        state_.vpin_high_since_ns[sym] = 0LL;
    }
    const bool vpin_dwell_met = (vpin_eff >= 0.65f) &&
                                (state_.vpin_high_since_ns[sym] > 0LL) &&
                                ((now_ns - state_.vpin_high_since_ns[sym]) >= VPIN_DWELL_NS);

    // RG-3 Schmitt-Trigger Hysteresis + Automatic AVALANCHE Recovery
    const float delta_hys = cfg_.delta_hys_k * sig_s;
    const bool jitter_calm = std::isfinite(state_.feed_jitter_s) && state_.feed_jitter_s < 0.050f;
    const bool entropy_stable = std::isfinite(state_.h_flow_global) && state_.h_flow_global >= 0.45f;
    int32_t reg = state_.regime[sym];
    const bool critical_spike = (s_now > cfg_.theta_crit && pi_real >= cfg_.pi_thresh && s_now > prev_s) ||
                                (kappa_crit <= 0.050f && state_.c_graph[sym] > 0.65f);
    if (critical_spike) {
        reg = REGIME_TOXIC_AVALANCHE;
    } else if (reg == REGIME_TOXIC_AVALANCHE) {
        if (jitter_calm && entropy_stable && state_.ofi_norm[sym] >= -0.15f && state_.kf_vel_bps[sym] >= -1.50f) {
            if (s_now <= cfg_.theta_warn && vpin_eff < 0.56f && kappa_crit > 0.10f) {
                reg = REGIME_BENIGN;
            } else {
                reg = REGIME_TRANSIENT_EXPLOIT;
            }
        } else if (s_now < cfg_.theta_warn - delta_hys && kappa_crit > 0.12f) {
            reg = REGIME_BENIGN;
        } else if (s_now < cfg_.theta_crit - delta_hys && kappa_crit > 0.08f) {
            reg = REGIME_TRANSIENT_EXPLOIT;
        }
    } else if (reg == REGIME_BENIGN) {
        if (s_now > cfg_.theta_warn) {
            reg = REGIME_TRANSIENT_EXPLOIT;
        }
    } else if (reg == REGIME_TRANSIENT_EXPLOIT) {
        if (s_now < cfg_.theta_warn - delta_hys && vpin_eff < 0.50f) {
            reg = REGIME_BENIGN;
        }
    }
    // VPIN toxicity floor: require >= 300ms dwell at vpin_smooth >= 0.65 plus rising-edge/graph/flow confirmation
    // to prevent network bursts from falsely saturating into REGIME_TOXIC_AVALANCHE.
    if ((vpin_dwell_met && (!jitter_calm || !entropy_stable ||
                            (state_.c_graph[sym] >= 0.50f && state_.ofi_norm[sym] < -0.15f && state_.kf_vel_bps[sym] < -0.50f))) ||
        (vpin_dwell_met && s_now > prev_s && state_.ofi_norm[sym] < -0.25f && state_.kf_vel_bps[sym] < -0.75f)) {
        reg = REGIME_TOXIC_AVALANCHE;
    } else if (reg == REGIME_BENIGN &&
               (vpin_eff >= 0.56f ||
                (vpin_eff >= 0.48f && (state_.ofi_norm[sym] < -0.10f || state_.kf_vel_bps[sym] < -0.75f)))) {
        reg = REGIME_TRANSIENT_EXPLOIT;
    }
    state_.regime[sym] = reg;
}

void UnifiedKernel::stage4_pulse_forward(int32_t sym) noexcept {
    // x_feat[8] = {kf_vel_bps, c_graph, p_whale, vpin, s_t, h_flow, phi_ou, queue_imb}
    float* x = state_.last_x[sym];
    x[0] = simd::clampf(state_.kf_vel_bps[sym] * 0.1f, -3.0f, 3.0f);
    x[1] = state_.c_graph[sym];
    x[2] = state_.p_whale[sym];
    x[3] = state_.vpin[sym];
    x[4] = simd::clampf(state_.s_t[sym] * 0.25f, -2.0f, 3.0f);
    x[5] = state_.h_flow_global;
    x[6] = state_.phi_ou[sym];
    x[7] = state_.queue_imb[sym];

    float* h = state_.last_h[sym];
    float* g = state_.last_g[sym];
    std::memset(g, 0, sizeof(float) * PULSE_D);

    // Compact 8 -> 16 Padé tanh layer parameterized by subspace psi_0 + mu * A (NEON vectorized)
    float mean_logit = 0.0f;
#if SOVEREIGN_HAS_NEON
    alignas(16) float logits[PULSE_DELL];
    for (int32_t l = 0; l < PULSE_DELL; ++l) {
        logits[l] = simd::dot_8(state_.psi_0[l], x) + simd::dot_8(state_.a_proj[l], state_.mu_sub);
    }
    for (int32_t l = 0; l < PULSE_DELL; l += 4) {
        const float32x4_t v_act = simd::tanh_pade_x4(vld1q_f32(logits + l));
        vst1q_f32(h + l, v_act);
    }
    mean_logit = simd::dot_16(state_.nu_out, h);
    for (int32_t l = 0; l < PULSE_DELL; ++l) {
        const float act = h[l];
        const float d_act = 1.0f - act * act;
        simd::madd_8(g, state_.a_proj[l], state_.nu_out[l] * d_act);
    }
#else
    for (int32_t l = 0; l < PULSE_DELL; ++l) {
        const float base = simd::dot_8(state_.psi_0[l], x);
        const float sub = simd::dot_8(state_.a_proj[l], state_.mu_sub);
        const float act = simd::tanh_pade_f32(base + sub);
        h[l] = act;
        mean_logit += state_.nu_out[l] * act;
        const float d_act = 1.0f - act * act;
        simd::madd_8(g, state_.a_proj[l], state_.nu_out[l] * d_act);
    }
#endif

    // Probit-Logit predictive variance: h^T Sigma h
    float quad = 0.0f;
    for (int32_t i = 0; i < PULSE_DELL; ++i) {
        const float row_sum = simd::dot_16(state_.sigma_out[i], h);
        quad += h[i] * row_sum;
    }
    const float denom = std::sqrt(1.0f + (PI_F / 8.0f) * std::fmax(0.0f, quad));
    state_.p_hat_tox[sym] = simd::sigmoidf(mean_logit / denom);
}

void UnifiedKernel::stage4_pulse_mature_labels(int64_t now_ns) noexcept {
    // RG-5 Delayed-Label Maturity inside Snapshot Slice (ZERO allocations, rank-1 Sherman-Morrison)
    while (state_.ring.label_count > 0U) {
        const PulsePendingLabel& lbl = state_.ring.labels[state_.ring.label_tail];
        if (!lbl.active || (now_ns - lbl.fill_ts_ns) < PULSE_HORIZON_NS) {
            break;
        }

        const int32_t sym = lbl.sym;
        if (sym >= 0 && sym < N_ACTIVE && state_.book_valid[sym] && lbl.fill_px > 0.0) {
            const double mark_mid = 0.5 * (state_.best_bid[sym] + state_.best_ask[sym]);
            const double markout_bps = ((mark_mid - lbl.fill_px) / lbl.fill_px) * 1e4;
            const float y_n = (markout_bps < -0.5) ? 1.0f : 0.0f;

            // Compute predicted prob from stored hidden vector
            float logit = 0.0f;
            float s_h[PULSE_DELL]{};
            float quad = 0.0f;
            for (int32_t i = 0; i < PULSE_DELL; ++i) {
                logit += state_.nu_out[i] * lbl.h[i];
                s_h[i] = simd::dot_16(state_.sigma_out[i], lbl.h);
                quad += lbl.h[i] * s_h[i];
            }
            const float p_pred = simd::sigmoidf(logit);
            const float r_i = std::fmax(1e-3f, p_pred * (1.0f - p_pred));
            const float err = y_n - p_pred;

            // Rank-1 Sherman-Morrison R-VGA update on (nu_out, Sigma_16x16):
            // Sigma_new = Sigma - (r_i / (1 + r_i * h^T Sigma h)) * (Sigma h)(Sigma h)^T
            const float inv_denom_out = r_i / (1.0f + r_i * std::fmax(0.0f, quad));
            simd::madd_16(state_.nu_out, s_h, err * 0.5f);
            for (int32_t i = 0; i < PULSE_DELL; ++i) {
                state_.nu_out[i] = simd::clampf(state_.nu_out[i], -4.0f, 4.0f);
                simd::madd_16(state_.sigma_out[i], s_h, -inv_denom_out * s_h[i]);
                state_.sigma_out[i][i] = std::fmax(1e-4f, state_.sigma_out[i][i]);
            }

            // Rank-1 Sherman-Morrison update on subspace (mu_sub, Gamma_8x8)
            float g_g[PULSE_D]{};
            float quad_g = 0.0f;
            for (int32_t a = 0; a < PULSE_D; ++a) {
                g_g[a] = simd::dot_8(state_.gamma_sub[a], lbl.g_z);
                quad_g += lbl.g_z[a] * g_g[a];
            }
            const float inv_denom_sub = r_i / (1.0f + r_i * std::fmax(0.0f, quad_g));
            simd::madd_8(state_.mu_sub, g_g, err * 0.25f);
            for (int32_t a = 0; a < PULSE_D; ++a) {
                state_.mu_sub[a] = simd::clampf(state_.mu_sub[a], -2.5f, 2.5f);
                simd::madd_8(state_.gamma_sub[a], g_g, -inv_denom_sub * g_g[a]);
                state_.gamma_sub[a][a] = std::fmax(1e-4f, state_.gamma_sub[a][a]);
            }

            state_.r_vga_updates += 1ULL;
        }

        state_.ring.label_tail = (state_.ring.label_tail + 1U) & (RING_CAP - 1U);
        state_.ring.label_count -= 1U;
    }
}

void UnifiedKernel::update_ou_persistence(int32_t sym) noexcept {
    // O(1) Centered EW-RLS OU persistence phi_ou = S_xy / (S_xx + eps) updated on 250ms epoch.
    // Centering around EWMA ou_mean_x prevents non-zero anchor offsets or sign flips around 0 from falsely locking trending_defense.
    const float x_now = std::isfinite(state_.kf_x_bps[sym]) ? state_.kf_x_bps[sym] : 0.0f;
    const float prev_mean = std::isfinite(state_.ou_mean_x[sym]) ? state_.ou_mean_x[sym] : 0.0f;
    const float prev_ep = std::isfinite(state_.prev_epoch_x[sym]) ? state_.prev_epoch_x[sym] : x_now;
    const float dx_prev = prev_ep - prev_mean;
    const float next_mean = 0.05f * x_now + 0.95f * prev_mean;
    state_.ou_mean_x[sym] = std::isfinite(next_mean) ? next_mean : 0.0f;
    const float dx_now = x_now - state_.ou_mean_x[sym];

    state_.s_xx_ou[sym] = std::fmax(0.0f, 0.92f * state_.s_xx_ou[sym] + dx_prev * dx_prev);
    state_.s_xy_ou[sym] = 0.92f * state_.s_xy_ou[sym] + dx_prev * dx_now;
    if (!std::isfinite(state_.s_xx_ou[sym])) state_.s_xx_ou[sym] = 0.0f;
    if (!std::isfinite(state_.s_xy_ou[sym])) state_.s_xy_ou[sym] = 0.0f;
    state_.prev_epoch_x[sym] = x_now;

    if (state_.s_xx_ou[sym] < 0.25f) {
        state_.phi_ou[sym] = 0.72f;
        state_.trending_defense[sym] = 0;
        state_.t_exit_s[sym] = 15.0f;
        return;
    }

    const float phi = state_.s_xy_ou[sym] / (state_.s_xx_ou[sym] + 1e-4f);
    state_.phi_ou[sym] = simd::clampf(phi, 0.05f, 0.999f);

    if (state_.phi_ou[sym] >= 0.994f && std::fabs(state_.kf_vel_bps[sym]) >= 3.0f) {
        state_.trending_defense[sym] = 1;
        state_.t_exit_s[sym] = 12.0f;
    } else {
        state_.trending_defense[sym] = 0;
        const float safe_phi = simd::clampf(state_.phi_ou[sym], 0.15f, 0.993f);
        const float t_half_s = -0.25f * std::log(2.0f) / std::log(safe_phi);
        state_.t_exit_s[sym] = simd::clampf(2.5f * t_half_s * (1.0f - 0.75f * state_.p_hat_tox[sym]), 12.0f, 30.0f);
    }
}

void UnifiedKernel::run_snapshot_slice(int64_t now_ns) noexcept {
    const uint64_t t0 = monotonic_now_ns();
    state_.last_epoch_ns = now_ns;
    state_.epoch_count += 1LL;

    stage2_snapshot_rsvd();
    stage4_pulse_mature_labels(now_ns);

    constexpr float INV_LN2_F = 1.4426950408889634f;
    constexpr float ENTROPY_EPS0 = 0.05f;
    float h_sum = 0.0f;
    int32_t active_cnt = 0;
    for (int32_t i = 0; i < N_ACTIVE; ++i) {
        if (state_.book_valid[i]) {
            update_ou_persistence(i);
            const float ofi_c = simd::clampf(state_.ofi_norm[i], -1.0f, 1.0f);
            const float lb = 0.5f * (1.0f + ofi_c);
            const float p_b = simd::clampf((lb + ENTROPY_EPS0) / (1.0f + 2.0f * ENTROPY_EPS0), 1e-4f, 1.0f - 1e-4f);
            const float p_s = 1.0f - p_b;
            const float h_i = -(p_b * std::log(p_b) + p_s * std::log(p_s)) * INV_LN2_F;
            h_sum += std::isfinite(h_i) ? simd::clampf(h_i, 0.0f, 1.0f) : 1.0f;
            ++active_cnt;
        }
    }
    state_.h_flow_global = (active_cnt > 0)
        ? simd::clampf(h_sum / static_cast<float>(active_cnt), 0.1f, 1.0f)
        : 0.65f;

    const double eq = state_.equity_usdt();
    if (eq > state_.peak_equity_usdt) state_.peak_equity_usdt = eq;
    state_.max_slots = (eq >= TWO_SLOT_EQUITY_USDT) ? 2 : 1;

    if (!state_.circuit_breaker_triggered && state_.peak_equity_usdt > 0.0 && eq > 0.0) {
        const double dd = (state_.peak_equity_usdt - eq) / state_.peak_equity_usdt;
        if (dd >= CIRCUIT_BREAKER_DD_RATIO) {
            if (state_.cb_breach_count <= 0) {
                state_.cb_first_breach_ns = now_ns;
                state_.cb_breach_count = 1;
            } else {
                state_.cb_breach_count += 1;
            }
            if (state_.cb_breach_count >= CB_CONFIRM_MIN_SAMPLES &&
                (now_ns - state_.cb_first_breach_ns) >= CB_CONFIRM_MIN_SPAN_NS) {
                trigger_emergency_circuit_breaker(now_ns);
            }
        } else {
            state_.cb_breach_count = 0;
            state_.cb_first_breach_ns = 0;
        }
    }

    const uint64_t t1 = monotonic_now_ns();
    const uint64_t dt_ns = (t1 >= t0) ? (t1 - t0) : 0ULL;
    state_.snap_hist.record_ns(dt_ns);
    state_.last_snap_us = static_cast<float>(dt_ns) * 1e-3f;
}

void UnifiedKernel::check_circuit_breaker_fast(int64_t now_ns) noexcept {
    if (state_.circuit_breaker_triggered != 0) return;
    const double eq = state_.equity_usdt();
    if (eq > state_.peak_equity_usdt) {
        state_.peak_equity_usdt = eq;
    }
    state_.max_slots = (eq >= TWO_SLOT_EQUITY_USDT) ? 2 : 1;
    if (state_.peak_equity_usdt > 0.0 && eq > 0.0) {
        const double dd = (state_.peak_equity_usdt - eq) / state_.peak_equity_usdt;
        if (dd >= CIRCUIT_BREAKER_DD_RATIO) {
            if (state_.cb_breach_count <= 0) {
                state_.cb_first_breach_ns = now_ns;
                state_.cb_breach_count = 1;
            } else {
                state_.cb_breach_count += 1;
            }
            if (state_.cb_breach_count >= CB_CONFIRM_MIN_SAMPLES &&
                (now_ns - state_.cb_first_breach_ns) >= CB_CONFIRM_MIN_SPAN_NS) {
                trigger_emergency_circuit_breaker(now_ns);
            }
        } else {
            state_.cb_breach_count = 0;
            state_.cb_first_breach_ns = 0;
        }
    }
}

int32_t UnifiedKernel::stage5_rg4_spot_quote_and_exit(int32_t sym, int64_t now_ns) noexcept {
    // RG-4: NEVER overwrite kf_x_bps (P_fair) with Hawkes/PULSE outputs.
    const uint64_t t_stage5_start = monotonic_now_ns();
    const double anchor = state_.anchor_price[sym];
    const double tick = state_.tick_size[sym];
    const double b_bid = state_.best_bid[sym];
    const double b_ask = state_.best_ask[sym];
    const bool is_tier1_sym = (sym == 0 || sym == 1);
    if (!std::isfinite(anchor) || !std::isfinite(tick) || !std::isfinite(b_bid) || !std::isfinite(b_ask) ||
        anchor <= 0.0 || tick <= 0.0 || b_bid <= 0.0 || b_ask < b_bid || (!is_tier1_sym && b_ask <= b_bid)) {
        state_.exec_bid_px[sym] = 0.0;
        state_.last_action[sym] = ACTION_NONE;
        return ACTION_NONE;
    }

    // Circuit Breaker check -> exclusive COLLAR_IOC permission
    if (state_.circuit_breaker_triggered) {
        state_.exec_bid_px[sym] = 0.0;
        state_.clamped_kelly_notional[sym] = 0.0;
        state_.reject_code[sym] = 2;
        if (state_.inv_qty[sym] > 0.0) {
            state_.exec_ask_px[sym] = b_bid;
            state_.exec_qty[sym] = state_.inv_qty[sym];
            state_.last_action[sym] = ACTION_COLLAR_IOC_EXIT;
            return ACTION_COLLAR_IOC_EXIT;
        }
        state_.last_action[sym] = ACTION_NONE;
        return ACTION_NONE;
    }

    // Compute toxicity drift in bps & effective risk aversion gamma_eff
    const float alpha_tox_bps = -((state_.p_whale[sym] * cfg_.bar_imp_bps) +
                                  (state_.p_hat_tox[sym] * cfg_.bar_markout_bps)) * state_.c_graph[sym];
    const float rho_budget = simd::clampf(state_.last_snap_us / 1000.0f, 0.0f, 0.90f);
    const float gamma_eff = cfg_.gamma_0 * simd::exp_pade(cfg_.eta_h * state_.h_flow_global * state_.h_flow_global) /
                            std::fmax(0.05f, 1.0f - rho_budget);

    const double eq = state_.equity_usdt();
    const double max_pos_usdt = (eq >= TWO_SLOT_EQUITY_USDT) ? (0.48 * eq) : (0.95 * eq);
    const double max_qty = std::fmax(1e-8, max_pos_usdt / anchor);
    const float q_norm = simd::clampf(static_cast<float>(state_.inv_qty[sym] / max_qty), 0.0f, 1.0f);
    const float sig_rel2 = (cfg_.sig_rel_bps * 1e-4f) * (cfg_.sig_rel_bps * 1e-4f);

    const float raw_r_off = state_.kf_x_bps[sym] -
                            q_norm * gamma_eff * sig_rel2 * cfg_.tau_ttl_s * 1e4f +
                            alpha_tox_bps / std::fmax(1e-4f, cfg_.kappa_tox);
    const float r_off_bps = std::isfinite(raw_r_off) ? raw_r_off : 0.0f;

    float delta_bid_bps = cfg_.base_as_bps +
                          cfg_.c_as * cfg_.sig_rel_bps * std::sqrt(std::fmax(0.0f, cfg_.tau_cxl_s + state_.feed_jitter_s + cfg_.tau_snap_s)) +
                          cfg_.beta_exploit * std::fmax(0.0f, state_.s_t[sym] - cfg_.theta_warn) * cfg_.sig_p_bps;
    if (!std::isfinite(delta_bid_bps) || delta_bid_bps < 0.0f) {
        delta_bid_bps = cfg_.base_as_bps;
    }
    if (state_.regime[sym] == REGIME_TRANSIENT_EXPLOIT) {
        delta_bid_bps = std::fmin(delta_bid_bps, cfg_.delta_max_bps);
    }

    state_.r_off_bps[sym] = r_off_bps;
    state_.delta_bid_bps[sym] = delta_bid_bps;

    // 1. Unified OU-PULSE Spot Exit (inv_qty * P_fair >= $5.00), enforcing 3.5s min hold & +2.5 bps floor (except 3% CB)
    const double p_fair_raw = anchor * (1.0 + static_cast<double>(state_.kf_x_bps[sym]) * 1e-4);
    const double p_fair = (std::isfinite(p_fair_raw) && p_fair_raw > 0.0) ? p_fair_raw : 0.5 * (b_bid + b_ask);
    if (state_.inv_qty[sym] * p_fair >= state_.min_notional[sym] - 1e-6) {
        state_.exec_bid_px[sym] = 0.0;
        state_.clamped_kelly_notional[sym] = 0.0;
        state_.reject_code[sym] = 0;

        if (state_.ask_order_state[sym] == ORDER_PENDING_CANCEL) {
            state_.last_action[sym] = ACTION_NONE;
            return ACTION_NONE;
        }

        const int64_t held_ns = (state_.inv_opened_ns[sym] > 0 && now_ns > state_.inv_opened_ns[sym])
            ? (now_ns - state_.inv_opened_ns[sym])
            : 0LL;
        const float held_s = static_cast<float>(held_ns) * 1e-9f;
        const bool min_hold_elapsed = (held_ns >= MIN_HOLD_EXIT_NS);
        const bool above_be = p_fair >= state_.inv_entry_px[sym] * (1.0 + EXIT_FEE_GUARD_RATIO);
        const float eff_exit_s = above_be
            ? std::fmax(state_.t_exit_s[sym], 25.0f)
            : simd::clampf(state_.t_exit_s[sym], 12.0f, 30.0f);
        const float decay_frac = min_hold_elapsed
            ? simd::clampf(held_s / std::fmax(1.0f, eff_exit_s), 0.0f, 1.0f)
            : 0.0f;

        if (state_.peak_since_fill_px[sym] <= 0.0) {
            state_.peak_since_fill_px[sym] = std::fmax(state_.inv_entry_px[sym], p_fair);
        } else {
            state_.peak_since_fill_px[sym] = std::fmax(state_.peak_since_fill_px[sym], p_fair);
        }

        const double tick_bps = (p_fair > 0.0) ? (tick / p_fair) * 1e4 : 1.0;
        const double atr_b = std::fmax(1.0, static_cast<double>(state_.atr_bps[sym]));
        const double delta_trail_bps = std::fmax(
            3.5 * tick_bps,
            3.0 * atr_b * (1.0 - 0.50 * static_cast<double>(state_.p_hat_tox[sym]))
        );
        const bool peak_reached_be = (state_.inv_entry_px[sym] > 0.0) &&
            (state_.peak_since_fill_px[sym] >= state_.inv_entry_px[sym] * (1.0 + 7.0e-4));
        const bool trail_breached = peak_reached_be &&
            (p_fair <= state_.peak_since_fill_px[sym] * (1.0 - delta_trail_bps * 1e-4)) &&
            (held_ns >= TRAIL_MIN_HOLD_NS);
        const bool confirmed_down_flow = (held_s >= eff_exit_s) &&
            (state_.ofi_norm[sym] < -0.20f) &&
            (state_.kf_vel_bps[sym] < -0.50f);
        const bool confirmed_toxic_unwind = min_hold_elapsed &&
            (state_.ofi_norm[sym] < -0.15f) &&
            (state_.p_hat_tox[sym] > cfg_.p_cut ||
             state_.regime[sym] == REGIME_TOXIC_AVALANCHE ||
             (state_.vpin_smooth[sym] >= 0.65f && state_.kf_vel_bps[sym] < -0.50f));

        const double tp0_bps = std::fmax(12.0, std::fmin(22.0, static_cast<double>(state_.spread_bps[sym]) * 1.15 + 8.0));
        const double target_bps = tp0_bps * (1.0 - static_cast<double>(decay_frac));
        const double raw_ask = state_.inv_entry_px[sym] * (1.0 + target_bps * 1e-4);
        double exec_ask = std::ceil(raw_ask / tick) * tick;
        const double maker_safe_ask = (std::floor(b_bid / tick + 1e-9) + 1.0) * tick;
        const double min_guard_ask = std::ceil((state_.inv_entry_px[sym] * (1.0 + EXIT_FEE_GUARD_RATIO)) / tick) * tick;
        const bool max_sl_breached = (state_.inv_entry_px[sym] > 0.0) &&
            (p_fair <= state_.inv_entry_px[sym] * (1.0 - MAX_STOP_LOSS_RATIO));

        if (max_sl_breached || (min_hold_elapsed && (confirmed_down_flow || trail_breached || confirmed_toxic_unwind))) {
            exec_ask = maker_safe_ask;
        } else {
            exec_ask = std::fmax(exec_ask, std::fmax(maker_safe_ask, min_guard_ask));
        }
        if (state_.active_ask_px[sym] > 0.0) {
            // Monotonic maker exit ratchet (respects 12s / +2.5 bps floor, 1.5s reprice cooldown, and 1-tick step cap)
            exec_ask = std::fmin(state_.active_ask_px[sym], exec_ask);
            if (!min_hold_elapsed && !max_sl_breached) {
                exec_ask = std::fmax(exec_ask, std::fmax(min_guard_ask, maker_safe_ask));
            }
            if (!max_sl_breached && exec_ask < state_.active_ask_px[sym] - tick * 0.5) {
                const bool cooldown_active = (state_.reprice_ask_ns[sym] > 0) &&
                    ((now_ns - state_.reprice_ask_ns[sym]) < REPRICE_ASK_COOLDOWN_NS);
                if (cooldown_active) {
                    exec_ask = state_.active_ask_px[sym];
                } else {
                    const double one_tick_down = std::fmax(maker_safe_ask, state_.active_ask_px[sym] - tick);
                    exec_ask = std::fmax(exec_ask, one_tick_down);
                }
            }
        }
        if (!std::isfinite(exec_ask) || exec_ask <= 0.0) {
            exec_ask = maker_safe_ask;
        }
        state_.exec_ask_px[sym] = exec_ask;
        state_.exec_qty[sym] = state_.inv_qty[sym];
        const int32_t act = (state_.active_ask_px[sym] <= 0.0)
            ? ACTION_PLACE_MAKER_SELL
            : (std::fabs(exec_ask - state_.active_ask_px[sym]) >= tick * 0.5 ? ACTION_MODIFY_MAKER_SELL : ACTION_NONE);
        if (act == ACTION_PLACE_MAKER_SELL) {
            state_.ask_order_nonce[sym] = state_.next_order_nonce++;
            state_.ask_state_tick_id[sym] = state_.state_tick_seq++;
            state_.ask_order_qty[sym] = state_.inv_qty[sym];
            state_.ask_order_filled[sym] = 0.0;
            state_.ask_order_state[sym] = (state_.paper_trading != 0) ? ORDER_OPEN : ORDER_PENDING_NEW;
            state_.active_ask_px[sym] = exec_ask;
            state_.own_ask_px[sym] = exec_ask;
            state_.own_ask_qty[sym] = state_.inv_qty[sym];
            state_.reprice_ask_ns[sym] = now_ns;
            state_.total_orders_placed += 1ULL;
        } else if (act == ACTION_MODIFY_MAKER_SELL) {
            state_.ask_state_tick_id[sym] = state_.state_tick_seq++;
            state_.reprice_ask_ns[sym] = now_ns;
            state_.total_orders_placed += 1ULL;
            if (state_.paper_trading != 0) {
                state_.ask_order_nonce[sym] = state_.next_order_nonce++;
                state_.ask_order_qty[sym] = state_.inv_qty[sym];
                state_.ask_order_filled[sym] = 0.0;
                state_.ask_order_state[sym] = ORDER_OPEN;
                state_.active_ask_px[sym] = exec_ask;
                state_.own_ask_px[sym] = exec_ask;
                state_.own_ask_qty[sym] = state_.inv_qty[sym];
            } else {
                // Live Ghost-Order Prevention: retain active_ask_px/own_ask_px until exchange cancel ACK
                state_.ask_order_state[sym] = ORDER_PENDING_CANCEL;
                state_.ask_pending_cancel_ns[sym] = now_ns;
            }
        }
        state_.last_action[sym] = act;
        const uint64_t t_exit_end = monotonic_now_ns();
        state_.last_exit_stage_ns = (t_exit_end >= t_stage5_start) ? (t_exit_end - t_stage5_start) : 0ULL;
        return act;
    }
    const uint64_t t_exit_check = monotonic_now_ns();
    state_.last_exit_stage_ns = (t_exit_check >= t_stage5_start) ? (t_exit_check - t_stage5_start) : 0ULL;

    // 2. Entry Side / Dwarf Stub Top-Up (RG-4 Strict Tick Projection: allowTickImprove = false, 0% LIMIT_MAKER BUY)
    const double bbo_bid = std::floor(b_bid / tick + 1e-9) * tick;
    const bool competitive_bbo =
        (state_.regime[sym] != REGIME_TOXIC_AVALANCHE &&
         state_.vpin[sym] <= 0.60f &&
         state_.p_hat_tox[sym] < 0.62f &&
         state_.ofi_norm[sym] >= -0.35f);
    double exec_bid = bbo_bid;
    if (!competitive_bbo) {
        const double raw_bid = anchor * (1.0 + static_cast<double>(r_off_bps - delta_bid_bps) * 1e-4);
        const double floored_bid = std::floor(raw_bid / tick) * tick;
        if (std::isfinite(floored_bid) && floored_bid > 0.0 && floored_bid <= bbo_bid) {
            exec_bid = floored_bid;
        }
    }
    state_.exec_bid_px[sym] = (std::isfinite(exec_bid) && exec_bid > 0.0) ? std::fmin(b_bid, exec_bid) : b_bid;

    if (state_.bid_order_state[sym] == ORDER_PENDING_CANCEL) {
        state_.last_action[sym] = ACTION_NONE;
        return ACTION_NONE;
    }

    auto cancel_or_reject = [&](int32_t rej_code, bool is_adverse_cxl) noexcept -> int32_t {
        state_.reject_code[sym] = rej_code;
        state_.clamped_kelly_notional[sym] = 0.0;
        if (state_.active_bid_px[sym] > 0.0) {
            state_.bid_state_tick_id[sym] = state_.state_tick_seq++;
            if (state_.paper_trading != 0) {
                const double rel = std::fmin(state_.locked_usdt, state_.active_bid_reserved_usdt[sym]);
                if (rel > 0.0) {
                    state_.locked_usdt = std::fmax(0.0, state_.locked_usdt - rel);
                    state_.free_usdt += rel;
                }
                state_.active_bid_reserved_usdt[sym] = 0.0;
                state_.active_bid_px[sym] = 0.0;
                state_.active_bid_ts_ns[sym] = 0;
                state_.own_bid_px[sym] = 0.0;
                state_.own_bid_qty[sym] = 0.0;
                state_.bid_order_state[sym] = ORDER_EVICTED;
                state_.bid_order_qty[sym] = 0.0;
                state_.bid_order_filled[sym] = 0.0;
            } else {
                // Live Ghost-Order Prevention: hold escrow/own depth locked until exchange cancel ACK
                state_.bid_order_state[sym] = ORDER_PENDING_CANCEL;
                state_.bid_pending_cancel_ns[sym] = now_ns;
            }
            if (is_adverse_cxl) state_.total_adverse_cancels += 1ULL;
            else state_.total_stale_cancels += 1ULL;
            state_.last_action[sym] = ACTION_CANCEL_BUY;
            state_.ring.push_event(ExecEventSlot{
                now_ns, sym, ACTION_CANCEL_BUY, state_.regime[sym], 0,
                b_bid, 0.0, state_.p_whale[sym], state_.p_hat_tox[sym],
                state_.vpin[sym], state_.kf_x_bps[sym], r_off_bps - delta_bid_bps, state_.t_exit_s[sym]
            });
            return ACTION_CANCEL_BUY;
        }
        state_.last_action[sym] = ACTION_NONE;
        return ACTION_NONE;
    };

    const int64_t vpin_backoff_ns = compute_vpin_backoff_ns(state_.vpin_smooth[sym]);
    if (state_.engine_halted != 0) {
        return cancel_or_reject(REJECT_OPERATOR_HALT, false); // OPERATOR_HALT
    }

    // PATCH 2: Mathematical Decision Tree Root Gate (executed BEFORE any quoting or bypass)
    const bool root_alpha_valid = (state_.rls_edge > 0.0f) &&
                                  (state_.brain_toxic_halt == 0) &&
                                  (state_.circuit_breaker_triggered == 0);
    const bool smoothed_vpin_safe = (state_.vpin_smooth[sym] < 0.65f) ||
                                    (state_.vpin_high_since_ns[sym] == 0LL) ||
                                    ((now_ns - state_.vpin_high_since_ns[sym]) < VPIN_DWELL_NS);
    const bool filtered_ofi_safe = (state_.ofi_norm[sym] >= -0.55f) || (state_.kf_vel_bps[sym] >= -0.50f);
    const bool allow_new_maker_entry = root_alpha_valid && smoothed_vpin_safe && filtered_ofi_safe;

    if (!root_alpha_valid && state_.force_trade_mode == 0) {
        state_.clamped_kelly_notional[sym] = 0.0;
        if (state_.active_bid_px[sym] > 0.0 &&
            (state_.brain_toxic_halt != 0 || state_.rls_edge <= 0.0f)) {
            return cancel_or_reject(REJECT_NEGATIVE_ALPHA_OR_TOXIC, true);
        }
        state_.reject_code[sym] = REJECT_NEGATIVE_ALPHA_OR_TOXIC;
        state_.last_action[sym] = ACTION_NONE;
        return ACTION_NONE;
    }
    if (!smoothed_vpin_safe && state_.force_trade_mode == 0) {
        if (state_.active_bid_px[sym] > 0.0) {
            state_.toxic_delay_start_ns[sym] = now_ns;
            state_.toxic_veto_until_ns[sym] = now_ns + vpin_backoff_ns;
        }
        return cancel_or_reject(REJECT_TOXIC_VETO, true);
    }
    if (!filtered_ofi_safe && state_.force_trade_mode == 0 && state_.active_bid_px[sym] <= 0.0) {
        state_.clamped_kelly_notional[sym] = 0.0;
        state_.reject_code[sym] = REJECT_FLOW_CONTRADICTION;
        state_.last_action[sym] = ACTION_NONE;
        return ACTION_NONE;
    }

    if (state_.regime[sym] == REGIME_TOXIC_AVALANCHE) {
        if (state_.active_bid_px[sym] > 0.0) {
            state_.toxic_delay_start_ns[sym] = now_ns;
            state_.toxic_veto_until_ns[sym] = now_ns + vpin_backoff_ns;
        }
        return cancel_or_reject(REJECT_TOXIC_VETO, true); // TOXIC_VETO
    }
    const bool has_bn_fresh = state_.lead_valid[sym] != 0 && (now_ns - state_.last_bn_ns[sym]) <= 1'500'000'000LL;
    if ((state_.vpin[sym] >= 0.62f && (state_.ofi_norm[sym] < -0.15f || state_.kf_vel_bps[sym] < -0.75f)) ||
        (state_.p_hat_tox[sym] >= 0.65f && state_.ofi_norm[sym] < -0.15f) ||
        (state_.ofi_norm[sym] < -0.25f && state_.kf_vel_bps[sym] < -1.0f &&
         (!has_bn_fresh || state_.lead_delta_bps[sym] < -1.0f))) {
        if (state_.active_bid_px[sym] > 0.0) {
            state_.toxic_delay_start_ns[sym] = now_ns;
            state_.toxic_veto_until_ns[sym] = now_ns + vpin_backoff_ns;
        }
        return cancel_or_reject(10, true); // Immediate live toxicity eviction + VPIN exp backoff arm
    }
    if (state_.trending_defense[sym] != 0) {
        const int64_t bid_age_ns = (state_.active_bid_ts_ns[sym] > 0 && now_ns > state_.active_bid_ts_ns[sym])
            ? (now_ns - state_.active_bid_ts_ns[sym])
            : 0LL;
        if (state_.active_bid_px[sym] <= 0.0 || bid_age_ns >= MIN_TOXIC_CANCEL_HOLD_NS) {
            return cancel_or_reject(10, true); // TOXIC_VETO after 1.2s min bid hold
        }
    }

    const bool has_resting_buy = state_.active_bid_px[sym] > 0.0 ||
        state_.bid_order_state[sym] == ORDER_OPEN ||
        state_.bid_order_state[sym] == ORDER_PARTIALLY_FILLED ||
        state_.bid_order_state[sym] == ORDER_PENDING_NEW;
    const bool is_dwarf_stub = (state_.inv_qty[sym] > 1e-12) &&
        (state_.inv_qty[sym] * p_fair < state_.min_notional[sym] - 1e-6);

    const EntryGateRegime entry_reg = classify_entry_regime(state_.regime[sym], state_.phi_ou[sym]);
    float eff_lead_floor_bps = 0.0f;
    const bool lead_gate_ok = evaluate_ranging_lead_entry_gate_f32(
        entry_reg,
        state_.lead_delta_bps[sym],
        state_.vpin[sym],
        state_.ofi_norm[sym],
        &eff_lead_floor_bps
    );
    state_.effective_lead_floor_bps[sym] = eff_lead_floor_bps;
    state_.last_eval_lead_delta_bps[sym] = state_.lead_delta_bps[sym];
    state_.last_eval_lead_floor_bps[sym] = eff_lead_floor_bps;

    const bool ofi_lead_clean = (state_.vpin[sym] <= 0.60f) &&
        (state_.ofi_norm[sym] >= -0.35f) &&
        (!has_bn_fresh || state_.force_trade_mode != 0 || lead_gate_ok);

    float dyn_min_spread_bps = 0.0f;
    float eval_spread_bps = 0.0f;
    const bool spread_gate_ok = evaluate_spread_entry_gate_for_symbol(
        sym,
        b_bid,
        b_ask,
        tick,
        state_.vpin[sym],
        state_.h_flow_global,
        state_.phi_ou[sym],
        ofi_lead_clean,
        &dyn_min_spread_bps,
        &eval_spread_bps,
        cfg_.base_as_bps,
        cfg_.vpin_slope_bps
    );
    state_.dynamic_min_spread_bps[sym] = dyn_min_spread_bps;

    const uint64_t t_kelly0 = monotonic_now_ns();
    const double step = state_.step_size[sym];
    const float p_bayes = simd::clampf(1.0f - state_.p_hat_tox[sym], 0.05f, 0.95f);
    const float raw_kelly = simd::clampf(0.50f * p_bayes, 0.0f, 0.50f);
    const float slot_hint = (state_.max_slots >= 2) ? 0.48f : 0.95f;
    const double sym_throttle = (state_.sym_loss_streak[sym] >= 2) ? 0.50 : 1.0;
    const double resting_bid_escrow = has_resting_buy
        ? ((state_.active_bid_reserved_usdt[sym] > 0.0)
               ? std::fmin(state_.locked_usdt, state_.active_bid_reserved_usdt[sym])
               : std::fmin(state_.locked_usdt, state_.active_bid_px[sym] * state_.own_bid_qty[sym]))
        : 0.0;
    const double available_usdt_for_order = state_.free_usdt + resting_bid_escrow;
    const double raw_clamped_notional = compute_clamped_kelly_notional(
        eq,
        raw_kelly,
        p_bayes,
        slot_hint * static_cast<float>(sym_throttle),
        available_usdt_for_order,
        state_.min_notional[sym],
        step,
        state_.exec_bid_px[sym],
        state_.rls_edge
    );
    state_.clamped_kelly_notional[sym] = raw_clamped_notional;
    const uint64_t t_kelly1 = monotonic_now_ns();
    state_.last_kelly_ns = (t_kelly1 >= t_kelly0) ? (t_kelly1 - t_kelly0) : 0ULL;

    if (!has_resting_buy) {
        if (state_.warmup_active != 0 && state_.force_trade_mode == 0) {
            state_.clamped_kelly_notional[sym] = 0.0;
            state_.reject_code[sym] = 3; // GENESIS_WARMUP
            state_.last_action[sym] = ACTION_NONE;
            return ACTION_NONE;
        }
        if ((state_.last_exit_ns[sym] > 0 && (now_ns - state_.last_exit_ns[sym]) < 2'000'000'000LL) ||
            (state_.sym_loss_cooldown_until_ns[sym] > now_ns)) {
            state_.clamped_kelly_notional[sym] = 0.0;
            state_.reject_code[sym] = 6; // COOLDOWN
            state_.last_action[sym] = ACTION_NONE;
            return ACTION_NONE;
        }
        if (!spread_gate_ok) {
            state_.clamped_kelly_notional[sym] = 0.0;
            state_.reject_code[sym] = 7; // SPREAD_TOO_TIGHT
            state_.last_action[sym] = ACTION_NONE;
            return ACTION_NONE;
        }
        if (state_.force_trade_mode == 0 &&
            (state_.vpin[sym] >= 0.60f || state_.p_hat_tox[sym] >= 0.58f)) {
            const bool severe_dump = state_.ofi_norm[sym] < -0.25f && state_.kf_vel_bps[sym] < -1.50f;
            const bool delay_unarmed = state_.toxic_delay_start_ns[sym] == 0LL;
            if (severe_dump) {
                state_.toxic_delay_start_ns[sym] = now_ns;
                state_.toxic_veto_until_ns[sym] = now_ns + vpin_backoff_ns;
                state_.clamped_kelly_notional[sym] = 0.0;
                state_.reject_code[sym] = 10; // TOXIC_VETO (dump active -> exponential VPIN backoff)
                state_.last_action[sym] = ACTION_NONE;
                return ACTION_NONE;
            } else if (delay_unarmed || now_ns < state_.toxic_veto_until_ns[sym]) {
                if (delay_unarmed) {
                    state_.toxic_delay_start_ns[sym] = now_ns;
                    state_.toxic_veto_until_ns[sym] = now_ns + vpin_backoff_ns;
                }
                state_.clamped_kelly_notional[sym] = 0.0;
                state_.reject_code[sym] = 10; // TOXIC_VETO (Exponential VPIN Backoff waiting)
                state_.last_action[sym] = ACTION_NONE;
                return ACTION_NONE;
            } else {
                // Exponential backoff elapsed: re-evaluate calm jitter/entropy/flow before defensive re-quote
                const bool jitter_ok = std::isfinite(state_.feed_jitter_s) && state_.feed_jitter_s < 0.050f;
                const bool entropy_ok = std::isfinite(state_.h_flow_global) && state_.h_flow_global >= 0.45f;
                const bool flow_ok = state_.ofi_norm[sym] >= -0.04f && state_.kf_vel_bps[sym] >= -0.45f && state_.p_hat_tox[sym] < 0.68f;
                if (jitter_ok && entropy_ok && flow_ok) {
                    state_.toxic_delay_start_ns[sym] = 0LL;
                    state_.toxic_veto_until_ns[sym] = 0LL;
                } else {
                    state_.toxic_veto_until_ns[sym] = now_ns + vpin_backoff_ns;
                    state_.clamped_kelly_notional[sym] = 0.0;
                    state_.reject_code[sym] = 10;
                    state_.last_action[sym] = ACTION_NONE;
                    return ACTION_NONE;
                }
            }
        } else {
            state_.toxic_delay_start_ns[sym] = 0LL;
            state_.toxic_veto_until_ns[sym] = 0LL;
        }
        if (!allow_new_maker_entry && state_.force_trade_mode == 0) {
            state_.clamped_kelly_notional[sym] = 0.0;
            state_.reject_code[sym] = !root_alpha_valid
                ? REJECT_NEGATIVE_ALPHA_OR_TOXIC
                : (!smoothed_vpin_safe ? REJECT_TOXIC_VETO : REJECT_FLOW_CONTRADICTION);
            state_.last_action[sym] = ACTION_NONE;
            return ACTION_NONE;
        }
        const bool eth_rls_trend_bypass = (sym == 1) &&
            (state_.rls_edge > 0.0f) &&
            (state_.brain_toxic_halt == 0) &&
            (entry_reg == ENTRY_REGIME_TRENDING_UP || state_.brain_trending != 0);
        if (state_.force_trade_mode == 0 &&
            !eth_rls_trend_bypass &&
            state_.ofi_norm[sym] < -0.55f &&
            state_.kf_vel_bps[sym] < -1.50f &&
            (!has_bn_fresh || state_.lead_delta_bps[sym] < -2.0f)) {
            state_.clamped_kelly_notional[sym] = 0.0;
            state_.reject_code[sym] = REJECT_FLOW_CONTRADICTION; // FLOW_CONTRADICTION (falling-knife veto)
            state_.last_action[sym] = ACTION_NONE;
            return ACTION_NONE;
        }
        if (state_.force_trade_mode == 0 &&
            state_.s_t[sym] > 1.35f &&
            state_.ofi_norm[sym] < -0.05f) {
            state_.clamped_kelly_notional[sym] = 0.0;
            state_.reject_code[sym] = REJECT_SCORE_LOW; // SCORE_LOW / ELEVATED_RESIDUAL_SURPRISE
            state_.last_action[sym] = ACTION_NONE;
            return ACTION_NONE;
        }
        const bool btc_fresh = state_.book_valid[0] != 0;
        if (btc_fresh && (state_.kf_vel_bps[0] < -3.0f || state_.lead_delta_bps[0] < -8.0f) && state_.force_trade_mode == 0) {
            state_.clamped_kelly_notional[sym] = 0.0;
            state_.reject_code[sym] = REJECT_BTC_SHIELD; // BTC_SHIELD
            state_.last_action[sym] = ACTION_NONE;
            return ACTION_NONE;
        }
        const bool has_bn = state_.lead_valid[sym] != 0 && (now_ns - state_.last_bn_ns[sym]) <= 1'500'000'000LL;
        if (has_bn && state_.force_trade_mode == 0 && !lead_gate_ok) {
            state_.clamped_kelly_notional[sym] = 0.0;
            state_.last_eval_lead_delta_bps[sym] = state_.lead_delta_bps[sym];
            state_.last_eval_lead_floor_bps[sym] = eff_lead_floor_bps;
            state_.reject_code[sym] = REJECT_LEAD_NOT_POSITIVE; // LEAD_NOT_POSITIVE
            state_.last_action[sym] = ACTION_NONE;
            return ACTION_NONE;
        }
    }

    int32_t active_slots = 0;
    for (int32_t i = 0; i < N_ACTIVE; ++i) {
        if (state_.inv_qty[i] > 0.0 || state_.active_bid_px[i] > 0.0) ++active_slots;
    }

    const double qty = (raw_clamped_notional >= state_.min_notional[sym] - 1e-6 &&
                        state_.exec_bid_px[sym] > 0.0 && step > 0.0)
        ? std::floor((raw_clamped_notional / state_.exec_bid_px[sym]) / step + 1e-9) * step
        : 0.0;
    state_.exec_qty[sym] = qty;

    const double order_notional = qty * state_.exec_bid_px[sym];
    if (!has_resting_buy) {
        const bool slot_permitted = is_dwarf_stub || (active_slots < state_.max_slots);
        if (slot_permitted &&
            order_notional >= state_.min_notional[sym] - 1e-6 &&
            state_.free_usdt + 1e-9 >= order_notional) {
            if (state_.paper_trading != 0) {
                const double reserve = std::fmin(state_.free_usdt, order_notional);
                state_.free_usdt = std::fmax(0.0, state_.free_usdt - reserve);
                state_.locked_usdt += reserve;
                state_.active_bid_reserved_usdt[sym] = reserve;
            }
            state_.reject_code[sym] = REJECT_NONE;
            state_.active_bid_px[sym] = state_.exec_bid_px[sym];
            state_.active_bid_ts_ns[sym] = now_ns;
            state_.own_bid_px[sym] = state_.exec_bid_px[sym];
            state_.own_bid_qty[sym] = qty;
            state_.bid_order_nonce[sym] = state_.next_order_nonce++;
            state_.bid_state_tick_id[sym] = state_.state_tick_seq++;
            state_.bid_order_qty[sym] = qty;
            state_.bid_order_filled[sym] = 0.0;
            state_.bid_order_state[sym] = (state_.paper_trading != 0) ? ORDER_OPEN : ORDER_PENDING_NEW;
            state_.total_orders_placed += 1ULL;
            state_.last_action[sym] = ACTION_PLACE_MAKER_BUY;
            state_.ring.push_event(ExecEventSlot{
                now_ns, sym, ACTION_PLACE_MAKER_BUY, state_.regime[sym], 0,
                state_.exec_bid_px[sym], qty, state_.p_whale[sym], state_.p_hat_tox[sym],
                state_.vpin[sym], state_.kf_x_bps[sym], r_off_bps - delta_bid_bps, state_.t_exit_s[sym]
            });
            return ACTION_PLACE_MAKER_BUY;
        }
        state_.clamped_kelly_notional[sym] = 0.0;
        if (!slot_permitted) {
            state_.reject_code[sym] = REJECT_MAX_SLOTS_REACHED;
        } else if (state_.free_usdt + 1e-9 < state_.min_notional[sym]) {
            state_.reject_code[sym] = REJECT_ESCROW_INSUFFICIENT;
        } else if (order_notional < state_.min_notional[sym] - 1e-6) {
            state_.reject_code[sym] = REJECT_MIN_NOTIONAL;
        } else {
            state_.reject_code[sym] = REJECT_ESCROW_INSUFFICIENT;
        }
        state_.last_action[sym] = ACTION_NONE;
        return ACTION_NONE;
    }

    state_.reject_code[sym] = REJECT_NONE;
    // Hardened Zombie-Bid Deadlock Guard (allowTickImprove = false, Reprice = 0 upward):
    // Deterministically cancel expired (3500ms TTL) or runaway-lagging resting bids and refund escrow.
    if (state_.active_bid_px[sym] > 0.0) {
        if (state_.active_bid_ts_ns[sym] <= 0 && now_ns > 0) {
            state_.active_bid_ts_ns[sym] = now_ns;
        }
        const int64_t resting_bid_age_ns = (state_.active_bid_ts_ns[sym] > 0 && now_ns > state_.active_bid_ts_ns[sym])
            ? (now_ns - state_.active_bid_ts_ns[sym])
            : 0LL;
        if (resting_bid_age_ns >= BUY_TTL_NS) {
            return cancel_or_reject(REJECT_BUY_TTL_EXPIRED, false);
        }
        const double runaway_threshold = std::fmax(2.0 * tick, state_.active_bid_px[sym] * UPWARD_RUNAWAY_MIN_BPS);
        if (resting_bid_age_ns >= UPWARD_RUNAWAY_HOLD_NS &&
            (b_bid - state_.active_bid_px[sym]) >= (runaway_threshold - 1e-12)) {
            return cancel_or_reject(REJECT_UPWARD_RUNAWAY, false);
        }
    }

    // RG Reprice Hysteresis: downward-only >= 2 ticks AND >= 3.0s AND (VPIN > 0.60 or >= 3.5 bps adverse fair drop)
    const bool downward = state_.exec_bid_px[sym] <= state_.active_bid_px[sym] - 2.0 * tick + 1e-12;
    const bool hyst_ok = (now_ns - state_.active_bid_ts_ns[sym]) >= REPRICE_HYST_NS;
    const double adverse_drop_bps = (state_.active_bid_px[sym] > 0.0 && p_fair > 0.0)
        ? (((state_.active_bid_px[sym] - p_fair) / state_.active_bid_px[sym]) * 1e4)
        : 0.0;
    const bool adverse_or_toxic_drop = (state_.vpin[sym] > 0.60f) || (adverse_drop_bps >= 3.50);
    if (downward && hyst_ok && adverse_or_toxic_drop && order_notional >= state_.min_notional[sym] - 1e-6) {
        if (state_.paper_trading != 0) {
            const double rel = std::fmin(state_.locked_usdt, state_.active_bid_reserved_usdt[sym]);
            if (state_.free_usdt + rel + 1e-9 < order_notional) {
                state_.last_action[sym] = ACTION_NONE;
                return ACTION_NONE;
            }
            if (rel > 0.0) {
                state_.locked_usdt = std::fmax(0.0, state_.locked_usdt - rel);
                state_.free_usdt += rel;
            }
            const double reserve = std::fmin(state_.free_usdt, order_notional);
            state_.free_usdt = std::fmax(0.0, state_.free_usdt - reserve);
            state_.locked_usdt += reserve;
            state_.active_bid_reserved_usdt[sym] = reserve;

            state_.active_bid_px[sym] = state_.exec_bid_px[sym];
            state_.active_bid_ts_ns[sym] = now_ns;
            state_.own_bid_px[sym] = state_.exec_bid_px[sym];
            state_.own_bid_qty[sym] = qty;
            state_.bid_order_nonce[sym] = state_.next_order_nonce++;
            state_.bid_order_qty[sym] = qty;
            state_.bid_order_filled[sym] = 0.0;
            state_.bid_order_state[sym] = ORDER_OPEN;
        } else {
            state_.bid_order_state[sym] = ORDER_PENDING_CANCEL;
            state_.bid_pending_cancel_ns[sym] = now_ns;
        }
        state_.bid_state_tick_id[sym] = state_.state_tick_seq++;
        state_.total_stale_cancels += 1ULL;
        state_.total_orders_placed += 1ULL;
        state_.last_action[sym] = ACTION_MODIFY_MAKER_BUY;
        return ACTION_MODIFY_MAKER_BUY;
    }

    state_.last_action[sym] = ACTION_NONE;
    return ACTION_NONE;
}

int32_t UnifiedKernel::on_tick(
    int32_t sym,
    double raw_bid_px,
    double raw_bid_qty,
    double raw_ask_px,
    double raw_ask_qty,
    int64_t now_ns,
    bool allow_inline_snapshot
) noexcept {
    if (sym < 0 || sym >= N_ACTIVE) return ACTION_NONE;
    const uint64_t t0 = monotonic_now_ns();

    const int64_t prev_ns = state_.last_mx_ns[sym];
    const float dt_s = (prev_ns > 0 && now_ns > prev_ns)
        ? simd::clampf(static_cast<float>(now_ns - prev_ns) * 1e-9f, 1e-4f, 1.0f)
        : 0.005f;

    stage0_rg1_prefilter(sym, raw_bid_px, raw_bid_qty, raw_ask_px, raw_ask_qty, now_ns);
    if (state_.crossed_book[sym] != 0) {
        state_.last_mx_ns[sym] = now_ns;
        const uint64_t t1 = monotonic_now_ns();
        const uint64_t dt_ns = (t1 >= t0) ? (t1 - t0) : 0ULL;
        state_.last_micro_ns = dt_ns;
        state_.last_hot_total_ns = state_.last_parse_ns + dt_ns;
        state_.hot_hist.record_ns(dt_ns);
        state_.total_ticks += 1ULL;
        return ACTION_CANCEL_BUY;
    }
    state_.last_mx_ns[sym] = now_ns;

    const bool has_bn = state_.lead_valid[sym] != 0 && (now_ns - state_.last_bn_ns[sym] <= 1'500'000'000LL);
    const float y_bn_bps = state_.micro_bn_bps[sym] - state_.basis_ema_bps[sym];

    stage1_bierman_kalman(sym, dt_s, state_.micro_mx_bps[sym], y_bn_bps, has_bn, false);
    const uint64_t t_micro = monotonic_now_ns();
    state_.last_micro_ns = (t_micro >= t0) ? (t_micro - t0) : 0ULL;

    stage2_hot_graph_coherence(sym);
    const uint64_t t_graph = monotonic_now_ns();
    state_.last_graph_ns = (t_graph >= t_micro) ? (t_graph - t_micro) : 0ULL;

    stage3_hawkes_vpin_schmitt(sym, now_ns);
    const uint64_t t_risk = monotonic_now_ns();
    state_.last_risk_ns = (t_risk >= t_graph) ? (t_risk - t_graph) : 0ULL;

    stage4_pulse_forward(sym);
    const uint64_t t_cont = monotonic_now_ns();
    state_.last_continuum_ns = (t_cont >= t_risk) ? (t_cont - t_risk) : 0ULL;

    const int32_t cb_before = state_.circuit_breaker_triggered;
    const bool had_inv_before_cb = state_.inv_qty[sym] > 0.0;
    if (allow_inline_snapshot) {
        if (state_.last_epoch_ns == 0 || (now_ns - state_.last_epoch_ns) >= EPOCH_NS) {
            run_snapshot_slice(now_ns);
        }
    } else if (state_.circuit_breaker_triggered == 0 && state_.inv_qty[sym] > 0.0) {
        check_circuit_breaker_fast(now_ns);
    }

    const uint64_t t_before_exec = monotonic_now_ns();
    int32_t act = stage5_rg4_spot_quote_and_exit(sym, now_ns);
    if (cb_before == 0 && state_.circuit_breaker_triggered != 0 && had_inv_before_cb &&
        act == ACTION_NONE && state_.exec_qty[sym] > 0.0) {
        act = ACTION_COLLAR_IOC_EXIT;
        state_.last_action[sym] = ACTION_COLLAR_IOC_EXIT;
    }

    const uint64_t t1 = monotonic_now_ns();
    state_.last_exec_ns = (t1 >= t_before_exec) ? (t1 - t_before_exec) : 0ULL;
    const uint64_t hot_ns = (t1 >= t0) ? (t1 - t0) : 0ULL;
    state_.last_hot_total_ns = state_.last_parse_ns + hot_ns;
    state_.hot_hist.record_ns(hot_ns);
    state_.total_ticks += 1ULL;
    return act;
}

void UnifiedKernel::on_trade(
    int32_t sym,
    double price,
    double qty,
    bool is_buy_aggressor,
    bool is_binance,
    int64_t now_ns,
    int64_t event_ts_ms
) noexcept {
    if (sym < 0 || sym >= N_ACTIVE || !std::isfinite(price) || !std::isfinite(qty) || qty <= 0.0 || price <= 0.0) return;
    const uint64_t t0 = monotonic_now_ns();

    const int64_t ex_ms = (event_ts_ms > 0) ? event_ts_ms : (now_ns / 1'000'000LL);
    const int64_t prev_ex_ms = state_.last_hawkes_ex_ms[sym];
    const float dt_ex_s = (prev_ex_ms > 0 && ex_ms >= prev_ex_ms)
        ? simd::clampf(static_cast<float>(ex_ms - prev_ex_ms) * 1e-3f, 0.0f, 5.0f)
        : 0.0f;
    if (ex_ms > prev_ex_ms) {
        state_.last_hawkes_ex_ms[sym] = ex_ms;
    }

    if (is_binance) {
        if (dt_ex_s > 0.0f) {
            state_.e_bn[sym] = simd::flush_subnormal_f32(state_.e_bn[sym] * simd::exp_pade_neg(cfg_.beta_bn * dt_ex_s));
        }
        if (!is_buy_aggressor) {
            state_.e_bn[sym] = std::fmin(50.0f, state_.e_bn[sym] + cfg_.alpha_bn * simd::clampf(static_cast<float>(qty * price) / 1000.0f, 0.05f, 3.0f));
        }
        const uint64_t t1 = monotonic_now_ns();
        const uint64_t dt_ns = (t1 >= t0) ? (t1 - t0) : 0ULL;
        state_.last_risk_ns = dt_ns;
        state_.last_hot_total_ns = state_.last_parse_ns + dt_ns;
        state_.hot_hist.record_ns(dt_ns);
        state_.total_ticks += 1ULL;
        return;
    }

    // Continuous trade-by-trade hybrid volume-synchronized VPIN ($50 virtual sub-buckets x 20 ring + $300 prior)
    const double raw_vol = price * qty;
    if (!std::isfinite(raw_vol) || raw_vol <= 0.0) return;
    const float vol_usdt = simd::clampf(static_cast<float>(raw_vol), 0.0f, 1e8f);
    state_.vpin_ema_vol[sym] = 0.05f * vol_usdt + 0.95f * state_.vpin_ema_vol[sym];

    const float v_bar = simd::clampf(
        std::fmax(VPIN_SUB_BUCKET_USDT, 0.25f * state_.vpin_ema_vol[sym]),
        VPIN_SUB_BUCKET_USDT,
        500.0f
    );
    float rem_split = std::fmin(vol_usdt, 1.5f * v_bar);
    int32_t split_iter = 0;
    while (rem_split > 1e-6f && split_iter++ <= VPIN_BUCKETS) {
        const float filled_cur = state_.vpin_bucket_buy[sym] + state_.vpin_bucket_sell[sym];
        const float space = std::fmax(0.0f, v_bar - filled_cur);
        const float chunk = (space > 1e-6f) ? std::fmin(rem_split, space) : rem_split;
        if (is_buy_aggressor) {
            state_.vpin_bucket_buy[sym] += chunk;
        } else {
            state_.vpin_bucket_sell[sym] += chunk;
        }
        rem_split -= chunk;

        const float cur_vol = state_.vpin_bucket_buy[sym] + state_.vpin_bucket_sell[sym];
        if (cur_vol >= v_bar - 1e-4f) {
            const float raw_imb = std::fabs(state_.vpin_bucket_buy[sym] - state_.vpin_bucket_sell[sym]);
            const int32_t ridx = state_.vpin_ring_idx[sym];
            const float prev_imb = state_.vpin_imb_ring[sym][ridx];
            const float prev_vol = state_.vpin_vol_ring[sym][ridx];
            state_.vpin_imb_ring[sym][ridx] = raw_imb;
            state_.vpin_vol_ring[sym][ridx] = cur_vol;
            if (ridx == 0) {
                float sum_imb = 0.0f;
                float sum_vol = 0.0f;
                for (int32_t k = 0; k < VPIN_BUCKETS; ++k) {
                    sum_imb += std::fmax(0.0f, state_.vpin_imb_ring[sym][k]);
                    sum_vol += std::fmax(0.0f, state_.vpin_vol_ring[sym][k]);
                }
                state_.vpin_running_sum[sym] = sum_imb;
                state_.vpin_running_vol_sum[sym] = sum_vol;
            } else {
                state_.vpin_running_sum[sym] = std::fmax(0.0f, state_.vpin_running_sum[sym] - prev_imb + raw_imb);
                state_.vpin_running_vol_sum[sym] = std::fmax(0.0f, state_.vpin_running_vol_sum[sym] - prev_vol + cur_vol);
            }
            state_.vpin_ring_idx[sym] = (ridx + 1) % VPIN_BUCKETS;
            state_.vpin_bucket_buy[sym] = 0.0f;
            state_.vpin_bucket_sell[sym] = 0.0f;
        }
    }
    const float rem_vol = state_.vpin_bucket_buy[sym] + state_.vpin_bucket_sell[sym];
    const float rem_imb = std::fabs(state_.vpin_bucket_buy[sym] - state_.vpin_bucket_sell[sym]);
    const float denom_vpin = state_.vpin_running_vol_sum[sym] + rem_vol + VPIN_PRIOR_VOL_USDT;
    const float inst_vpin = simd::clampf((state_.vpin_running_sum[sym] + rem_imb) / denom_vpin, 0.0f, 1.0f);
    state_.vpin[sym] = inst_vpin;

    const int64_t prev_vp_ns = state_.last_vpin_ns[sym];
    const float dt_vp_s = (prev_vp_ns > 0 && now_ns > prev_vp_ns)
        ? simd::clampf(static_cast<float>(now_ns - prev_vp_ns) * 1e-9f, 1e-4f, 5.0f)
        : 0.05f;
    state_.last_vpin_ns[sym] = now_ns;
    const float alpha_vpin = simd::clampf(1.0f - simd::exp_pade_neg(dt_vp_s / 1.5f), 1e-5f, 1.0f);
    state_.vpin_smooth[sym] = simd::flush_subnormal_f32(
        alpha_vpin * inst_vpin + (1.0f - alpha_vpin) * state_.vpin_smooth[sym]
    );
    if (state_.vpin_smooth[sym] >= 0.65f) {
        if (state_.vpin_high_since_ns[sym] == 0LL) {
            state_.vpin_high_since_ns[sym] = now_ns;
        }
    } else {
        state_.vpin_high_since_ns[sym] = 0LL;
    }

    // Update Hawkes sell shock using exchange event_ts_ms decay (immune to network-burst stalling)
    if (dt_ex_s > 0.0f) {
        state_.e_mx[sym] = simd::flush_subnormal_f32(state_.e_mx[sym] * simd::exp_pade_neg(cfg_.beta_mx * dt_ex_s));
    }
    if (!is_buy_aggressor) {
        state_.e_mx[sym] = std::fmin(50.0f, state_.e_mx[sym] + cfg_.alpha_mx * simd::clampf(vol_usdt / 500.0f, 0.05f, 2.5f));
    }

    const uint64_t t1 = monotonic_now_ns();
    const uint64_t dt_ns = (t1 >= t0) ? (t1 - t0) : 0ULL;
    state_.last_risk_ns = dt_ns;
    state_.last_hot_total_ns = state_.last_parse_ns + dt_ns;
    state_.hot_hist.record_ns(dt_ns);
    state_.total_ticks += 1ULL;
}

bool UnifiedKernel::simulate_fill(int32_t sym, bool is_buy, double fill_px, double fill_qty, int64_t now_ns) noexcept {
    if (sym < 0 || sym >= N_ACTIVE || !std::isfinite(fill_px) || !std::isfinite(fill_qty) || fill_px <= 0.0 || fill_qty <= 0.0) {
        return false;
    }

    if (is_buy) {
        const double cost = fill_px * fill_qty;
        if (!std::isfinite(cost) || cost <= 0.0) return false;
        // Idempotent SSOT reconciliation: update inv_qty/inv_cost even if Kotlin already updated locked/free balances
        const double avail_locked = std::fmin(state_.locked_usdt, state_.active_bid_reserved_usdt[sym]);
        const double from_locked = std::fmin(avail_locked, cost);
        const double from_free = std::fmin(state_.free_usdt, std::fmax(0.0, cost - from_locked));
        state_.locked_usdt = std::fmax(0.0, state_.locked_usdt - from_locked);
        state_.active_bid_reserved_usdt[sym] = std::fmax(0.0, state_.active_bid_reserved_usdt[sym] - from_locked);
        state_.free_usdt = std::fmax(0.0, state_.free_usdt - from_free);
        const double prev_qty = state_.inv_qty[sym];
        const double prev_cost = state_.inv_cost_usdt[sym];
        const double new_qty = prev_qty + fill_qty;
        const double new_cost = prev_cost + cost;
        state_.inv_qty[sym] = new_qty;
        state_.inv_cost_usdt[sym] = new_cost;
        state_.inv_entry_px[sym] = (new_qty > 0.0) ? (new_cost / new_qty) : fill_px;
        if (prev_qty <= 1e-12) {
            state_.inv_opened_ns[sym] = now_ns;
            state_.peak_since_fill_px[sym] = fill_px;
            state_.reprice_ask_ns[sym] = now_ns;
        } else {
            state_.peak_since_fill_px[sym] = std::fmax(state_.peak_since_fill_px[sym], fill_px);
        }

        state_.bid_order_filled[sym] += fill_qty;
        state_.bid_state_tick_id[sym] = state_.state_tick_seq++;
        const double step_tol = std::fmax(1e-12, state_.step_size[sym] * 0.5);
        const double remaining_bid = state_.bid_order_qty[sym] - state_.bid_order_filled[sym];
        if (state_.bid_order_qty[sym] > 0.0 && remaining_bid > step_tol && state_.active_bid_px[sym] > 0.0) {
            state_.bid_order_state[sym] = ORDER_PARTIALLY_FILLED;
            state_.own_bid_qty[sym] = remaining_bid;
        } else {
            const double rem_locked = std::fmin(state_.locked_usdt, state_.active_bid_reserved_usdt[sym]);
            if (rem_locked > 0.0) {
                state_.locked_usdt = std::fmax(0.0, state_.locked_usdt - rem_locked);
                state_.free_usdt += rem_locked;
            }
            state_.active_bid_reserved_usdt[sym] = 0.0;
            state_.active_bid_px[sym] = 0.0;
            state_.active_bid_ts_ns[sym] = 0;
            state_.own_bid_px[sym] = 0.0;
            state_.own_bid_qty[sym] = 0.0;
            state_.bid_order_qty[sym] = 0.0;
            state_.bid_order_filled[sym] = 0.0;
            state_.bid_order_state[sym] = ORDER_FILLED;
            state_.bid_pending_cancel_ns[sym] = 0;
        }
        state_.total_orders_filled += 1ULL;

        const double eq_after = state_.equity_usdt();
        if (state_.circuit_breaker_triggered == 0 && state_.peak_equity_usdt > 0.0 && eq_after > 0.0) {
            const double dd = (state_.peak_equity_usdt - eq_after) / state_.peak_equity_usdt;
            if (dd < CIRCUIT_BREAKER_DD_RATIO) {
                state_.cb_breach_count = 0;
                state_.cb_first_breach_ns = 0;
            }
        }

        // RG-5 Enqueue delayed markout context into RingBuffer256 (0 allocation)
        PulsePendingLabel lbl{};
        lbl.fill_ts_ns = now_ns;
        lbl.fill_px = fill_px;
        lbl.sym = sym;
        lbl.active = 1;
        std::memcpy(lbl.x_feat, state_.last_x[sym], sizeof(lbl.x_feat));
        std::memcpy(lbl.h, state_.last_h[sym], sizeof(lbl.h));
        std::memcpy(lbl.g_z, state_.last_g[sym], sizeof(lbl.g_z));
        state_.ring.enqueue_label(lbl);
        return true;
    }

    // Spot-only SELL (Invariant 1: inv_qty >= 0.0 always!)
    const double sell_qty = std::fmin(fill_qty, state_.inv_qty[sym]);
    if (sell_qty <= 0.0) return false;
    const double ratio = sell_qty / state_.inv_qty[sym];
    const double cost_rel = state_.inv_cost_usdt[sym] * ratio;
    const double proceeds = fill_px * sell_qty; // 0% LIMIT_MAKER fee (FEE_RATE = 0.0)
    const double pnl = proceeds - cost_rel;

    state_.free_usdt += proceeds;
    state_.realized_pnl_usdt += pnl;
    state_.inv_qty[sym] = std::fmax(0.0, state_.inv_qty[sym] - sell_qty);
    state_.inv_cost_usdt[sym] = std::fmax(0.0, state_.inv_cost_usdt[sym] - cost_rel);
    state_.ask_order_filled[sym] += sell_qty;
    state_.ask_state_tick_id[sym] = state_.state_tick_seq++;

    if (state_.inv_qty[sym] <= 1e-12) {
        state_.inv_qty[sym] = 0.0;
        state_.inv_cost_usdt[sym] = 0.0;
        state_.inv_entry_px[sym] = 0.0;
        state_.peak_since_fill_px[sym] = 0.0;
        state_.reprice_ask_ns[sym] = 0;
        state_.active_ask_px[sym] = 0.0;
        state_.own_ask_px[sym] = 0.0;
        state_.own_ask_qty[sym] = 0.0;
        state_.ask_order_qty[sym] = 0.0;
        state_.ask_order_filled[sym] = 0.0;
        state_.ask_order_state[sym] = ORDER_FILLED;
        state_.ask_pending_cancel_ns[sym] = 0;
        state_.inv_opened_ns[sym] = 0;
        state_.last_exit_ns[sym] = now_ns;
        if (pnl < -1e-6) {
            state_.sym_loss_streak[sym] += 1;
            if (state_.sym_loss_streak[sym] >= 2) {
                state_.sym_loss_cooldown_until_ns[sym] = now_ns + 15'000'000'000LL;
            }
        } else {
            state_.sym_loss_streak[sym] = 0;
            state_.sym_loss_cooldown_until_ns[sym] = 0;
        }
    } else if (state_.active_ask_px[sym] > 0.0) {
        state_.ask_order_state[sym] = ORDER_PARTIALLY_FILLED;
        state_.own_ask_qty[sym] = state_.inv_qty[sym];
    }
    state_.total_orders_filled += 1ULL;
    return true;
}

bool UnifiedKernel::reconcile_order_state(
    int32_t sym,
    bool is_buy,
    uint64_t nonce,
    int32_t new_state,
    double order_px,
    double filled_qty,
    double total_qty,
    int64_t now_ns
) noexcept {
    if (sym < 0 || sym >= N_ACTIVE) return false;
    if (new_state < ORDER_NONE || new_state > ORDER_EVICTED) return false;

    const double safe_px = (std::isfinite(order_px) && order_px > 0.0) ? order_px : 0.0;
    const double safe_filled = (std::isfinite(filled_qty) && filled_qty >= 0.0) ? filled_qty : 0.0;
    const double safe_total = (std::isfinite(total_qty) && total_qty >= 0.0) ? total_qty : 0.0;

    if (is_buy) {
        const int32_t cur_state = state_.bid_order_state[sym];
        const uint64_t cur_nonce = state_.bid_order_nonce[sym];
        const bool can_adopt_nonce = (cur_state == ORDER_NONE || cur_state == ORDER_EVICTED || cur_state == ORDER_FILLED) &&
            (new_state == ORDER_OPEN || new_state == ORDER_PENDING_NEW);
        if (nonce != 0ULL && cur_nonce != 0ULL && nonce != cur_nonce && !can_adopt_nonce) {
            return false; // Reject stale out-of-order exchange callback
        }
        if (nonce != 0ULL && (cur_nonce == 0ULL || can_adopt_nonce)) {
            state_.bid_order_nonce[sym] = nonce;
            if (nonce >= state_.next_order_nonce) {
                state_.next_order_nonce = nonce + 1ULL;
            }
        }
        state_.bid_order_state[sym] = new_state;
        state_.bid_state_tick_id[sym] = state_.state_tick_seq++;
        if (new_state == ORDER_NONE || new_state == ORDER_EVICTED || new_state == ORDER_FILLED) {
            const double rel = std::fmin(state_.locked_usdt, state_.active_bid_reserved_usdt[sym]);
            if (rel > 0.0) {
                state_.locked_usdt = std::fmax(0.0, state_.locked_usdt - rel);
                state_.free_usdt += rel;
            }
            state_.active_bid_reserved_usdt[sym] = 0.0;
            state_.active_bid_px[sym] = 0.0;
            state_.active_bid_ts_ns[sym] = 0;
            state_.own_bid_px[sym] = 0.0;
            state_.own_bid_qty[sym] = 0.0;
            state_.bid_order_qty[sym] = 0.0;
            state_.bid_order_filled[sym] = 0.0;
            state_.bid_pending_cancel_ns[sym] = 0;
            if (new_state == ORDER_EVICTED) {
                state_.bid_order_nonce[sym] = state_.next_order_nonce++;
            }
        } else {
            const double rem = (safe_total > safe_filled) ? (safe_total - safe_filled) : state_.own_bid_qty[sym];
            if (safe_px > 0.0) {
                state_.active_bid_px[sym] = safe_px;
                state_.own_bid_px[sym] = safe_px;
            }
            if (safe_total > 0.0) state_.bid_order_qty[sym] = safe_total;
            if (safe_filled > 0.0) state_.bid_order_filled[sym] = safe_filled;
            if (rem > 0.0) state_.own_bid_qty[sym] = rem;
            if (new_state == ORDER_OPEN || new_state == ORDER_PARTIALLY_FILLED) {
                state_.bid_pending_cancel_ns[sym] = 0;
                if (state_.active_bid_ts_ns[sym] <= 0 && now_ns > 0) {
                    state_.active_bid_ts_ns[sym] = now_ns;
                }
                if (state_.paper_trading != 0 && state_.active_bid_px[sym] > 0.0 && state_.own_bid_qty[sym] > 0.0) {
                    const double target_res = state_.active_bid_px[sym] * state_.own_bid_qty[sym];
                    const double delta = target_res - state_.active_bid_reserved_usdt[sym];
                    if (delta > 1e-12) {
                        const double move = std::fmin(delta, state_.free_usdt);
                        state_.free_usdt = std::fmax(0.0, state_.free_usdt - move);
                        state_.locked_usdt += move;
                        state_.active_bid_reserved_usdt[sym] += move;
                    } else if (delta < -1e-12) {
                        const double rel = std::fmin(-delta, state_.locked_usdt);
                        state_.locked_usdt = std::fmax(0.0, state_.locked_usdt - rel);
                        state_.free_usdt += rel;
                        state_.active_bid_reserved_usdt[sym] = std::fmax(0.0, state_.active_bid_reserved_usdt[sym] - rel);
                    }
                }
            }
        }
        return true;
    }

    const int32_t cur_state = state_.ask_order_state[sym];
    const uint64_t cur_nonce = state_.ask_order_nonce[sym];
    const bool can_adopt_nonce = (cur_state == ORDER_NONE || cur_state == ORDER_EVICTED || cur_state == ORDER_FILLED) &&
        (new_state == ORDER_OPEN || new_state == ORDER_PENDING_NEW);
    if (nonce != 0ULL && cur_nonce != 0ULL && nonce != cur_nonce && !can_adopt_nonce) {
        return false; // Reject stale out-of-order exchange callback
    }
    if (nonce != 0ULL && (cur_nonce == 0ULL || can_adopt_nonce)) {
        state_.ask_order_nonce[sym] = nonce;
        if (nonce >= state_.next_order_nonce) {
            state_.next_order_nonce = nonce + 1ULL;
        }
    }
    state_.ask_order_state[sym] = new_state;
    state_.ask_state_tick_id[sym] = state_.state_tick_seq++;
    if (new_state == ORDER_NONE || new_state == ORDER_EVICTED || new_state == ORDER_FILLED) {
        state_.active_ask_px[sym] = 0.0;
        state_.own_ask_px[sym] = 0.0;
        state_.own_ask_qty[sym] = 0.0;
        state_.ask_order_qty[sym] = 0.0;
        state_.ask_order_filled[sym] = 0.0;
        state_.ask_pending_cancel_ns[sym] = 0;
        if (new_state == ORDER_EVICTED) {
            state_.ask_order_nonce[sym] = state_.next_order_nonce++;
        }
    } else {
        const double rem = (safe_total > safe_filled) ? (safe_total - safe_filled) : state_.own_ask_qty[sym];
        if (safe_px > 0.0) {
            state_.active_ask_px[sym] = safe_px;
            state_.own_ask_px[sym] = safe_px;
        }
        if (safe_total > 0.0) state_.ask_order_qty[sym] = safe_total;
        if (safe_filled > 0.0) state_.ask_order_filled[sym] = safe_filled;
        if (rem > 0.0) state_.own_ask_qty[sym] = rem;
        if (new_state == ORDER_OPEN || new_state == ORDER_PARTIALLY_FILLED) {
            state_.ask_pending_cancel_ns[sym] = 0;
        }
    }
    return true;
}

void UnifiedKernel::trigger_emergency_circuit_breaker(int64_t now_ns) noexcept {
    state_.circuit_breaker_triggered = 1;
    for (int32_t i = 0; i < N_ACTIVE; ++i) {
        const double rel = std::fmin(state_.locked_usdt, state_.active_bid_reserved_usdt[i]);
        if (rel > 0.0) {
            state_.locked_usdt = std::fmax(0.0, state_.locked_usdt - rel);
            state_.free_usdt += rel;
        }
        state_.active_bid_reserved_usdt[i] = 0.0;
        state_.active_bid_px[i] = 0.0;
        state_.active_bid_ts_ns[i] = 0;
        state_.own_bid_px[i] = 0.0;
        state_.own_bid_qty[i] = 0.0;
        state_.bid_order_state[i] = ORDER_EVICTED;
        state_.bid_order_qty[i] = 0.0;
        state_.bid_order_filled[i] = 0.0;
        if (state_.inv_qty[i] > 0.0 && state_.best_bid[i] > 0.0) {
            // COLLAR_IOC emergency spot liquidation strictly under 3.00% CB
            state_.exec_ask_px[i] = state_.best_bid[i];
            state_.exec_qty[i] = state_.inv_qty[i];
            state_.last_action[i] = ACTION_COLLAR_IOC_EXIT;
            if (state_.paper_trading != 0) {
                simulate_fill(i, false, state_.best_bid[i], state_.inv_qty[i], now_ns);
            }
        }
    }
}

} // namespace sovereign
