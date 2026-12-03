#pragma once

#include "neon_math.hpp"

#include <cmath>
#include <cstdint>
#include <cstring>

namespace sovereign {

// Constitutional & Architecture Constants (Invariants 1..5)
inline constexpr int32_t N_ACTIVE = 10;
inline constexpr int32_t N_PAD = 16; // Power-of-two NEON lane padded universe
inline constexpr int32_t VPIN_BUCKETS = 20;
inline constexpr float VPIN_SUB_BUCKET_USDT = 50.0f;
inline constexpr float VPIN_PRIOR_VOL_USDT = 300.0f;
inline constexpr int32_t RSVD_R = 4;
inline constexpr int32_t RSVD_P = 4;
inline constexpr int32_t RSVD_K = 8; // r + p
inline constexpr int32_t PULSE_M = 8;
inline constexpr int32_t PULSE_DELL = 16;
inline constexpr int32_t PULSE_D = 8;
inline constexpr int32_t RING_CAP = 256;
inline constexpr int32_t HIST_BUCKETS = 64;

inline constexpr bool SPOT_ONLY = true;
inline constexpr int32_t LEVERAGE = 1;
inline constexpr double FEE_RATE = 0.0;
inline constexpr double MIN_NOTIONAL_USDT = 5.0;
inline constexpr double TWO_SLOT_EQUITY_USDT = 11.40;
inline constexpr double CIRCUIT_BREAKER_DD_RATIO = 0.03;

inline constexpr int64_t EPOCH_NS = 250'000'000LL;            // 250 ms ZOH snapshot slice
inline constexpr int64_t PULSE_HORIZON_NS = 3'500'000'000LL;   // 3.5s delayed markout horizon
inline constexpr int64_t REPRICE_HYST_NS = 3'000'000'000LL;    // 3.0 s downward reprice hysteresis
inline constexpr int64_t TOXIC_DELAY_REQUOTE_NS = 80'000'000LL;  // 80 ms base for VPIN exponential backoff
inline constexpr int64_t VPIN_BACKOFF_BASE_NS = 80'000'000LL;      // 80 ms base delay
inline constexpr float VPIN_BACKOFF_SLOPE = 5.5f;
inline constexpr float VPIN_BACKOFF_HINGE = 0.45f;
inline constexpr int64_t MIN_TOXIC_CANCEL_HOLD_NS = 1'200'000'000LL; // 1.2s min bid hold vs transient trend veto
inline constexpr int64_t BUY_TTL_NS = 3'500'000'000LL;               // 3.5s deterministic BUY quote TTL (cures zombie bids)
inline constexpr int64_t UPWARD_RUNAWAY_HOLD_NS = 1'200'000'000LL;   // 1.2s min hold before canceling orphan lagging bid
inline constexpr double UPWARD_RUNAWAY_MIN_BPS = 2.0e-4;             // >= max(2*tick, 2.0 bps) best_bid run-away
inline constexpr int64_t MIN_HOLD_EXIT_NS = 12'000'000'000LL;        // 12.0s anti-whipsaw min hold
inline constexpr int64_t REPRICE_ASK_COOLDOWN_NS = 1'500'000'000LL;  // 1.5s ask ratchet cooldown
inline constexpr int64_t TRAIL_MIN_HOLD_NS = MIN_HOLD_EXIT_NS; // 12.0s min hold before ATR trail unwind
inline constexpr int64_t VPIN_DWELL_NS = 300'000'000LL;              // 300ms dwell before toxic avalanche latch
inline constexpr int32_t CB_CONFIRM_MIN_SAMPLES = 3;                 // 3 consecutive samples >= 3% DD
inline constexpr int64_t CB_CONFIRM_MIN_SPAN_NS = 250'000'000LL;     // >= 250ms confirmation window
inline constexpr double EXIT_FEE_GUARD_RATIO = 2.5e-4;               // +2.5 bps maker floor guard
inline constexpr double MAX_STOP_LOSS_RATIO = 0.0045;                // <= 45 bps max stop-loss (TPO Exit)

/**
 * Exponential VPIN backoff using zero-libm Padé (2,2) exp_pade() for sub-8us hot-path latency:
 *   tau_backoff = 80ms * exp(5.5 * max(0, VPIN - 0.45))
 */
inline int64_t compute_vpin_backoff_ns(float vpin) noexcept {
    const float v = simd::clampf(vpin, 0.0f, 1.0f);
    const float excess = (v > VPIN_BACKOFF_HINGE) ? (v - VPIN_BACKOFF_HINGE) : 0.0f;
    const float mult = simd::exp_pade(VPIN_BACKOFF_SLOPE * excess);
    return static_cast<int64_t>(static_cast<float>(VPIN_BACKOFF_BASE_NS) * mult);
}

enum RegimeState : int32_t {
    REGIME_BENIGN = 0,
    REGIME_TRANSIENT_EXPLOIT = 1,
    REGIME_TOXIC_AVALANCHE = 2
};

enum ExecAction : int32_t {
    ACTION_NONE = 0,
    ACTION_PLACE_MAKER_BUY = 1,
    ACTION_MODIFY_MAKER_BUY = 2,
    ACTION_CANCEL_BUY = 3,
    ACTION_PLACE_MAKER_SELL = 4,
    ACTION_MODIFY_MAKER_SELL = 5,
    ACTION_COLLAR_IOC_EXIT = 6
};

enum OrderStateEnum : int32_t {
    ORDER_NONE = 0,
    ORDER_PENDING_NEW = 1,
    ORDER_OPEN = 2,
    ORDER_PARTIALLY_FILLED = 3,
    ORDER_PENDING_CANCEL = 4,
    ORDER_FILLED = 5,
    ORDER_EVICTED = 6
};

enum RejectCode : int32_t {
    REJECT_NONE = 0,
    REJECT_OPERATOR_HALT = 1,
    REJECT_CIRCUIT_BREAKER = 2,
    REJECT_GENESIS_WARMUP = 3,
    REJECT_COOLDOWN = 6,
    REJECT_SPREAD_TOO_TIGHT = 7,
    REJECT_TOXIC_VETO = 10,
    REJECT_BTC_SHIELD = 11,
    REJECT_FLOW_CONTRADICTION = 12,
    REJECT_SCORE_LOW = 14,
    REJECT_ESCROW_INSUFFICIENT = 19,
    REJECT_LEAD_NOT_POSITIVE = 21,
    REJECT_MAX_SLOTS_REACHED = 22,
    REJECT_MIN_NOTIONAL = 23,
    REJECT_BUY_TTL_EXPIRED = 24,
    REJECT_UPWARD_RUNAWAY = 25,
    REJECT_NEGATIVE_ALPHA_OR_TOXIC = 26
};

// O(1) 64-Bucket Nanosecond Latency Histogram (125 ns linear buckets: [0..7875ns], bucket 63 = >=7875ns)
struct alignas(64) Histogram64 {
    uint64_t buckets[HIST_BUCKETS]{};
    uint64_t count = 0;
    uint64_t sum_ns = 0;
    uint64_t max_ns = 0;

    inline void reset() noexcept {
        std::memset(buckets, 0, sizeof(buckets));
        count = 0;
        sum_ns = 0;
        max_ns = 0;
    }

    inline void record_ns(uint64_t ns) noexcept {
        uint64_t b = ns / 125ULL;
        if (b >= static_cast<uint64_t>(HIST_BUCKETS)) {
            b = static_cast<uint64_t>(HIST_BUCKETS - 1);
        }
        buckets[b] += 1ULL;
        count += 1ULL;
        sum_ns += ns;
        if (ns > max_ns) max_ns = ns;
    }

    inline double mean_us() const noexcept {
        if (count == 0ULL) return 0.0;
        return (static_cast<double>(sum_ns) / static_cast<double>(count)) * 1e-3;
    }

    inline uint64_t percentile_ns(double q) const noexcept {
        if (count == 0ULL) return 0ULL;
        const uint64_t target = static_cast<uint64_t>(
            std::ceil(q * static_cast<double>(count))
        );
        uint64_t cum = 0ULL;
        for (int32_t i = 0; i < HIST_BUCKETS; ++i) {
            cum += buckets[i];
            if (cum >= target) {
                return static_cast<uint64_t>(i + 1) * 125ULL;
            }
        }
        return max_ns;
    }

    inline double p99_us() const noexcept {
        return static_cast<double>(percentile_ns(0.99)) * 1e-3;
    }
};

struct alignas(64) ExecEventSlot {
    int64_t ts_ns = 0;
    int32_t sym = -1;
    int32_t action = ACTION_NONE;
    int32_t regime = REGIME_BENIGN;
    int32_t reserved = 0;
    double price = 0.0;
    double qty = 0.0;
    float p_whale = 0.0f;
    float p_hat_tox = 0.0f;
    float vpin = 0.0f;
    float kf_x_bps = 0.0f;
    float exec_bid_bps = 0.0f;
    float t_exit_s = 0.0f;
};

struct alignas(64) PulsePendingLabel {
    int64_t fill_ts_ns = 0;
    double fill_px = 0.0;
    int32_t sym = -1;
    int32_t active = 0;
    float x_feat[PULSE_M]{};
    float h[PULSE_DELL]{};
    float g_z[PULSE_D]{};
};

// Zero-allocation 256-slot primitive execution & delayed-label ring buffer
struct alignas(64) RingBuffer256 {
    ExecEventSlot events[RING_CAP]{};
    PulsePendingLabel labels[RING_CAP]{};
    uint32_t event_head = 0;
    uint32_t event_count = 0;
    uint32_t label_head = 0;
    uint32_t label_tail = 0;
    uint32_t label_count = 0;

    inline void reset() noexcept {
        std::memset(events, 0, sizeof(events));
        std::memset(labels, 0, sizeof(labels));
        event_head = 0;
        event_count = 0;
        label_head = 0;
        label_tail = 0;
        label_count = 0;
    }

    inline void push_event(const ExecEventSlot& ev) noexcept {
        events[event_head & (RING_CAP - 1U)] = ev;
        event_head += 1U;
        if (event_count < static_cast<uint32_t>(RING_CAP)) {
            event_count += 1U;
        }
    }

    inline void enqueue_label(const PulsePendingLabel& lbl) noexcept {
        if (label_count >= static_cast<uint32_t>(RING_CAP)) {
            // Drop oldest un-matured label without allocating
            label_tail = (label_tail + 1U) & (RING_CAP - 1U);
            label_count -= 1U;
        }
        labels[label_head & (RING_CAP - 1U)] = lbl;
        label_head = (label_head + 1U) & (RING_CAP - 1U);
        label_count += 1U;
    }
};

// Unified Monolithic SoA Kernel State (100% stack/single-block aligned, ZERO dynamic containers)
struct alignas(64) KernelState {
    // --- Hybrid Float64 Price Anchors, Exchange Rules & 4-Bucket Accounting ---
    alignas(64) double anchor_price[N_PAD]{};
    alignas(64) double tick_size[N_PAD]{};
    alignas(64) double step_size[N_PAD]{};
    alignas(64) double min_notional[N_PAD]{};

    alignas(64) double best_bid[N_PAD]{};
    alignas(64) double best_ask[N_PAD]{};
    alignas(64) double best_bid_qty[N_PAD]{};
    alignas(64) double best_ask_qty[N_PAD]{};

    alignas(64) double lead_bid[N_PAD]{};
    alignas(64) double lead_ask[N_PAD]{};
    alignas(64) double lead_bid_qty[N_PAD]{};
    alignas(64) double lead_ask_qty[N_PAD]{};

    alignas(64) double own_bid_px[N_PAD]{};
    alignas(64) double own_bid_qty[N_PAD]{};
    alignas(64) double own_ask_px[N_PAD]{};
    alignas(64) double own_ask_qty[N_PAD]{};

    alignas(64) double inv_qty[N_PAD]{};
    alignas(64) double inv_entry_px[N_PAD]{};
    alignas(64) double inv_cost_usdt[N_PAD]{};

    alignas(64) double exec_bid_px[N_PAD]{};
    alignas(64) double exec_ask_px[N_PAD]{};
    alignas(64) double exec_qty[N_PAD]{};

    alignas(64) double active_bid_px[N_PAD]{};
    alignas(64) double active_bid_reserved_usdt[N_PAD]{};
    alignas(64) int64_t active_bid_ts_ns[N_PAD]{};
    alignas(64) double active_ask_px[N_PAD]{};
    alignas(64) int64_t inv_opened_ns[N_PAD]{};

    // --- Ghost-Order Prevention FSM (OrderStateEnum + 64-bit Nonce + Tick-ID) ---
    alignas(64) int32_t bid_order_state[N_PAD]{};
    alignas(64) uint64_t bid_order_nonce[N_PAD]{};
    alignas(64) uint64_t bid_state_tick_id[N_PAD]{};
    alignas(64) double bid_order_qty[N_PAD]{};
    alignas(64) double bid_order_filled[N_PAD]{};
    alignas(64) int64_t bid_pending_cancel_ns[N_PAD]{};

    alignas(64) int32_t ask_order_state[N_PAD]{};
    alignas(64) uint64_t ask_order_nonce[N_PAD]{};
    alignas(64) uint64_t ask_state_tick_id[N_PAD]{};
    alignas(64) double ask_order_qty[N_PAD]{};
    alignas(64) double ask_order_filled[N_PAD]{};
    alignas(64) int64_t ask_pending_cancel_ns[N_PAD]{};

    uint64_t next_order_nonce = 1ULL;
    uint64_t state_tick_seq = 1ULL;

    alignas(64) double micro_mx_px[N_PAD]{};
    alignas(64) double micro_bn_px[N_PAD]{};
    alignas(64) int64_t last_exit_ns[N_PAD]{};
    alignas(64) int64_t sym_loss_cooldown_until_ns[N_PAD]{};
    alignas(64) int64_t toxic_veto_until_ns[N_PAD]{};
    alignas(64) int64_t toxic_delay_start_ns[N_PAD]{};
    alignas(64) int32_t sym_loss_streak[N_PAD]{};
    alignas(64) int32_t reject_code[N_PAD]{};

    double initial_capital_usdt = 10.0;
    double free_usdt = 10.0;
    double locked_usdt = 0.0;
    double realized_pnl_usdt = 0.0;
    double peak_equity_usdt = 10.0;
    int32_t circuit_breaker_triggered = 0;
    int32_t max_slots = 1;
    int32_t engine_halted = 0;
    int32_t paper_trading = 1;
    int32_t force_trade_mode = 0;
    int32_t warmup_active = 0;
    float rls_edge = 0.0f;
    int32_t brain_trending = 0;
    int32_t brain_toxic_halt = 0;
    int32_t cb_breach_count = 0;
    int64_t cb_first_breach_ns = 0;
    uint64_t crossed_shield_count = 0ULL;

    // --- Stage 0: RG-1 Own-Order Stripping, Stability & Anti-Spoof Pre-Filter (Float32) ---
    alignas(64) float ema_qty_bid[N_PAD]{};
    alignas(64) float ema_qty_ask[N_PAD]{};
    alignas(64) float dt_stable_bid_s[N_PAD]{};
    alignas(64) float dt_stable_ask_s[N_PAD]{};
    alignas(64) float prev_raw_bid_qty[N_PAD]{};
    alignas(64) float prev_raw_ask_qty[N_PAD]{};
    alignas(64) float micro_mx_bps[N_PAD]{};
    alignas(64) float micro_bn_bps[N_PAD]{};
    alignas(64) float prev_micro_mx_bps[N_PAD]{};
    alignas(64) float ofi_norm[N_PAD]{};
    alignas(64) float queue_imb[N_PAD]{};
    alignas(64) float d_erode[N_PAD]{};
    alignas(64) float spread_bps[N_PAD]{};
    alignas(64) float lead_delta_bps[N_PAD]{};
    alignas(64) int32_t crossed_book[N_PAD]{};
    alignas(64) int32_t resync_required[N_PAD]{};
    alignas(64) int32_t book_valid[N_PAD]{};
    alignas(64) int32_t lead_valid[N_PAD]{};
    alignas(64) int64_t prev_ofi_ns[N_PAD]{};
    alignas(64) int64_t last_atr_ns[N_PAD]{};
    alignas(64) double prev_fair_px[N_PAD]{};
    alignas(64) float atr_bps[N_PAD]{};

    // --- Stage 1: Subtraction-Free Bierman 2x2 Scalar UDU^T Kalman Filter ---
    alignas(64) float kf_x_bps[N_PAD]{};
    alignas(64) float kf_vel_bps[N_PAD]{};
    alignas(64) float kf_d0[N_PAD]{};
    alignas(64) float kf_d1[N_PAD]{};
    alignas(64) float kf_u[N_PAD]{};
    alignas(64) float basis_ema_bps[N_PAD]{};
    alignas(64) float r_base_mx[N_PAD]{};
    alignas(64) float r_base_bn[N_PAD]{};
    alignas(64) int64_t last_mx_ns[N_PAD]{};
    alignas(64) int64_t last_bn_ns[N_PAD]{};

    // Ping-Pong Epoch Accumulators (RG-2 ZOH)
    alignas(64) float front_dp[N_PAD]{};
    alignas(64) float front_ofi[N_PAD]{};
    alignas(64) float back_dp[N_PAD]{};
    alignas(64) float back_ofi[N_PAD]{};
    alignas(64) float front_prev_x[N_PAD]{};
    alignas(64) int32_t front_ticks[N_PAD]{};

    // --- Stage 2: RG-2 Anti-TOXIN Sparse Directed Magnetic Graph + RSVD (q=1, r=4, k=8) ---
    alignas(64) float u_r[RSVD_R][N_PAD]{}; // Row-major [r][sym] for 4-lane NEON dot
    alignas(64) float lambda_r[RSVD_R]{};
    alignas(64) float c_graph[N_PAD]{};
    alignas(64) float h_adj[N_PAD][N_PAD]{};
    alignas(64) float m_mat[N_PAD][N_PAD]{};
    alignas(64) float omega_rademacher[N_PAD][RSVD_K]{};
    int64_t last_epoch_ns = 0;
    int64_t epoch_count = 0;

    // --- Stage 3: SIMD Hawkes (Padé 2,2) + O(1) VPIN + RG-3 Dynamic Roll-Sigma ---
    alignas(64) float e_bn[N_PAD]{};
    alignas(64) float e_mx[N_PAD]{};
    alignas(64) float mean_w_mx[N_PAD]{};
    alignas(64) float p_whale[N_PAD]{};
    alignas(64) float kappa_crit[N_PAD]{};
    alignas(64) int64_t last_hawkes_ns[N_PAD]{};
    alignas(64) int64_t last_hawkes_ex_ms[N_PAD]{};

    alignas(64) float vpin_imb_ring[N_PAD][VPIN_BUCKETS]{};
    alignas(64) float vpin_vol_ring[N_PAD][VPIN_BUCKETS]{};
    alignas(64) float vpin_running_sum[N_PAD]{};
    alignas(64) float vpin_running_vol_sum[N_PAD]{};
    alignas(64) float vpin_bucket_buy[N_PAD]{};
    alignas(64) float vpin_bucket_sell[N_PAD]{};
    alignas(64) float vpin_bucket_target[N_PAD]{};
    alignas(64) float vpin_ema_vol[N_PAD]{};
    alignas(64) float vpin[N_PAD]{};
    alignas(64) float vpin_smooth[N_PAD]{};
    alignas(64) int64_t last_vpin_ns[N_PAD]{};
    alignas(64) int64_t vpin_high_since_ns[N_PAD]{};
    alignas(64) int32_t vpin_ring_idx[N_PAD]{};

    alignas(64) int64_t last_welford_ns[N_PAD]{};
    alignas(64) float ew_mu_t[N_PAD]{};
    alignas(64) float ew_var_t[N_PAD]{};
    alignas(64) float ew_mu_d[N_PAD]{};
    alignas(64) float ew_var_d[N_PAD]{};
    alignas(64) float ew_mu_s[N_PAD]{};
    alignas(64) float ew_var_s[N_PAD]{};
    alignas(64) float s_t[N_PAD]{};
    alignas(64) float prev_s_t[N_PAD]{};
    alignas(64) float pi_real[N_PAD]{};
    alignas(64) int32_t regime[N_PAD]{};

    // --- Stage 4: Compact PULSE (M=8, D_ell=16, d=8) Online Bayesian Predictor ---
    alignas(64) float psi_0[PULSE_DELL][PULSE_M]{};
    alignas(64) float a_proj[PULSE_DELL][PULSE_D]{};
    alignas(64) float mu_sub[PULSE_D]{};
    alignas(64) float gamma_sub[PULSE_D][PULSE_D]{};
    alignas(64) float nu_out[PULSE_DELL]{};
    alignas(64) float sigma_out[PULSE_DELL][PULSE_DELL]{};

    alignas(64) float last_x[N_PAD][PULSE_M]{};
    alignas(64) float last_h[N_PAD][PULSE_DELL]{};
    alignas(64) float last_g[N_PAD][PULSE_D]{};
    alignas(64) float p_hat_tox[N_PAD]{};
    uint64_t r_vga_updates = 0ULL;

    // --- Stage 5: RG-4 Drift-Adjusted Spot Avellaneda-Stoikov & OU-PULSE Exit ---
    alignas(64) float ou_mean_x[N_PAD]{};
    alignas(64) float s_xx_ou[N_PAD]{};
    alignas(64) float s_xy_ou[N_PAD]{};
    alignas(64) float prev_epoch_x[N_PAD]{};
    alignas(64) float phi_ou[N_PAD]{};
    alignas(64) float t_exit_s[N_PAD]{};
    alignas(64) float r_off_bps[N_PAD]{};
    alignas(64) float delta_bid_bps[N_PAD]{};
    alignas(64) int32_t trending_defense[N_PAD]{};
    alignas(64) int32_t last_action[N_PAD]{};
    alignas(64) float dynamic_min_spread_bps[N_PAD]{};
    alignas(64) float effective_lead_floor_bps[N_PAD]{};
    alignas(64) float last_eval_lead_delta_bps[N_PAD]{};
    alignas(64) float last_eval_lead_floor_bps[N_PAD]{};
    alignas(64) double clamped_kelly_notional[N_PAD]{};
    alignas(64) int64_t reprice_ask_ns[N_PAD]{};
    alignas(64) double peak_since_fill_px[N_PAD]{};

    // --- Telemetry & Accounting Summaries ---
    float h_flow_global = 0.5f;
    float last_snap_us = 0.0f;
    float feed_jitter_s = 0.0f;
    uint64_t total_ticks = 0ULL;
    uint64_t total_orders_placed = 0ULL;
    uint64_t total_orders_filled = 0ULL;
    uint64_t total_adverse_cancels = 0ULL;
    uint64_t total_stale_cancels = 0ULL;

    // Per-tick stage telemetry (written on hot path, read off-heap by JNI)
    uint64_t last_parse_ns = 0ULL;
    uint64_t last_micro_ns = 0ULL;
    uint64_t last_graph_ns = 0ULL;
    uint64_t last_continuum_ns = 0ULL;
    uint64_t last_risk_ns = 0ULL;
    uint64_t last_kelly_ns = 0ULL;
    uint64_t last_exit_stage_ns = 0ULL;
    uint64_t last_exec_ns = 0ULL;
    uint64_t last_hot_total_ns = 0ULL;

    // --- Profilers & Ring Buffer ---
    Histogram64 hot_hist{};
    Histogram64 snap_hist{};
    RingBuffer256 ring{};

    inline double asset_value_usdt() const noexcept {
        double val = 0.0;
        for (int32_t i = 0; i < N_ACTIVE; ++i) {
            if (std::isfinite(inv_qty[i]) && inv_qty[i] > 0.0) {
                const double mark = (std::isfinite(best_bid[i]) && std::isfinite(best_ask[i]) &&
                                     best_bid[i] > 0.0 && best_ask[i] > 0.0)
                    ? 0.5 * (best_bid[i] + best_ask[i])
                    : (anchor_price[i] > 0.0 ? anchor_price[i] : inv_entry_px[i]);
                if (std::isfinite(mark) && mark > 0.0) {
                    val += inv_qty[i] * mark;
                }
            }
        }
        return std::isfinite(val) ? val : 0.0;
    }

    inline double equity_usdt() const noexcept {
        const double eq = free_usdt + locked_usdt + asset_value_usdt();
        return std::isfinite(eq) ? eq : initial_capital_usdt;
    }

    inline double unrealized_pnl_usdt() const noexcept {
        double cost = 0.0;
        for (int32_t i = 0; i < N_ACTIVE; ++i) {
            if (std::isfinite(inv_qty[i]) && inv_qty[i] > 0.0 && std::isfinite(inv_cost_usdt[i])) {
                cost += inv_cost_usdt[i];
            }
        }
        const double upnl = asset_value_usdt() - cost;
        return std::isfinite(upnl) ? upnl : 0.0;
    }

    inline double conservation_delta() const noexcept {
        const double lhs = free_usdt + locked_usdt + asset_value_usdt();
        const double rhs = initial_capital_usdt + realized_pnl_usdt + unrealized_pnl_usdt();
        const double delta = std::fabs(lhs - rhs);
        return std::isfinite(delta) ? delta : 0.0;
    }

    inline double fill_rate_pct() const noexcept {
        if (total_orders_placed == 0ULL) return 0.0;
        const double raw = (static_cast<double>(total_orders_filled) / static_cast<double>(total_orders_placed)) * 100.0;
        return std::fmin(100.0, raw);
    }

    inline double adverse_fill_pct() const noexcept {
        if (total_orders_placed == 0ULL) return 0.0;
        return (static_cast<double>(total_adverse_cancels) / static_cast<double>(total_orders_placed)) * 100.0;
    }

    inline double adverse_cancel_rate_pct() const noexcept {
        return adverse_fill_pct();
    }

    inline double cancel_to_fill_ratio() const noexcept {
        const uint64_t total_cancels = total_adverse_cancels + total_stale_cancels;
        if (total_orders_filled == 0ULL) return static_cast<double>(total_cancels);
        return static_cast<double>(total_cancels) / static_cast<double>(total_orders_filled);
    }
};

} // namespace sovereign
