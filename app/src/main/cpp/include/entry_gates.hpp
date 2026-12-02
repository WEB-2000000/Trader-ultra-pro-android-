#pragma once

#include <cmath>
#include <cstdint>

namespace sovereign {

// Entry-Gate Calibration Constants (Spot-Only 1x, 0% LIMIT_MAKER, Zero Heap Alloc)
inline constexpr float GATE_BASE_AS_BPS = 0.75f;
inline constexpr float GATE_VPIN_SLOPE_BPS = 2.00f;
inline constexpr float GATE_VPIN_HINGE = 0.35f;
inline constexpr float GATE_ENTROPY_HINGE = 0.50f;
inline constexpr float GATE_RELAX_ALPHA = 0.45f;
inline constexpr float GATE_MIN_ENTROPY_RELAX = 0.55f;
inline constexpr float GATE_RANGING_PHI_OU_MAX = 0.992f;

inline constexpr float GATE_KELLY_P_BAYES_CAP = 0.50f;
inline constexpr double GATE_MIN_ORDER_NOTIONAL_USDT = 5.00;
inline constexpr double GATE_MIN_ELIGIBLE_EQUITY_USDT = 5.05;
inline constexpr double GATE_TWO_SLOT_EQUITY_USDT = 11.40;

enum EntryGateRegime : int32_t {
    ENTRY_REGIME_RANGING = 0,
    ENTRY_REGIME_TRENDING_UP = 1,
    ENTRY_REGIME_AVALANCHE = 2
};

inline float clamp_unit_f32(float v) noexcept {
    if (!(v == v)) return 0.0f; // NaN-safe without std::isnan branch surprises
    return fminf(1.0f, fmaxf(0.0f, v));
}

/**
 * Classifies kernel regime + OU persistence into the quoting entry regime:
 * - REGIME_TOXIC_AVALANCHE (2) -> ENTRY_REGIME_AVALANCHE (strict positive lead)
 * - phi_ou < 0.992f (non-avalanche) -> ENTRY_REGIME_RANGING
 * - phi_ou >= 0.992f -> ENTRY_REGIME_TRENDING_UP (strict positive lead)
 */
inline EntryGateRegime classify_entry_regime(int32_t kernel_regime, float phi_ou) noexcept {
    if (kernel_regime == 2) {
        return ENTRY_REGIME_AVALANCHE;
    }
    if (phi_ou < GATE_RANGING_PHI_OU_MAX) {
        return ENTRY_REGIME_RANGING;
    }
    return ENTRY_REGIME_TRENDING_UP;
}

/**
 * Computes bid-ask spread in basis points (Float32):
 *   spread_bps = (best_ask - best_bid) / mid_price * 10000.0f
 */
inline float compute_spread_bps_f32(float best_bid, float best_ask, float mid_price) noexcept {
    if (!std::isfinite(best_bid) || !std::isfinite(best_ask) || !std::isfinite(mid_price) ||
        best_bid <= 0.0f || best_ask <= best_bid || mid_price <= 0.0f) {
        return 0.0f;
    }
    return ((best_ask - best_bid) / mid_price) * 10000.0f;
}

/**
 * Dynamic Flow-Entropy-Coupled Breakeven Spread Gate (Float32):
 *
 * 1) Adverse-selection floor scales linearly with toxic flow (VPIN) above 0.35:
 *      c_as_bps = base_as_bps + vpin_slope_bps * fmaxf(0.0f, vpin - 0.35f)
 *
 * 2) In RANGING regime (phi_ou < 0.992f), symmetric two-sided flow (flow_entropy -> 1.0)
 *    reduces directional adverse selection via entropy relaxation:
 *      entropy_relax = fmaxf(0.55f, 1.0f - 0.45f * fmaxf(0.0f, flow_entropy - 0.50f))
 *    Outside RANGING, entropy_relax = 1.0f.
 *
 * 3) Dynamic minimum viable spread respects the discrete MEXC exchangeInfo tick floor:
 *      tick_bps = (tick_size / mid_price) * 10000.0f
 *      dynamic_min_spread_bps = fmaxf(tick_bps, 2.0f * c_as_bps * entropy_relax)
 */
inline float compute_dynamic_min_spread_bps_f32(
    float tick_size,
    float mid_price,
    float vpin,
    float flow_entropy,
    float phi_ou,
    float base_as_bps = GATE_BASE_AS_BPS,
    float vpin_slope_bps = GATE_VPIN_SLOPE_BPS
) noexcept {
    const float vpin_c = clamp_unit_f32(vpin);
    const float entropy_c = clamp_unit_f32(flow_entropy);
    const float phi_c = std::isfinite(phi_ou) ? phi_ou : 0.85f;
    const float tick_bps = (std::isfinite(tick_size) && std::isfinite(mid_price) &&
                            tick_size > 0.0f && mid_price > 0.0f)
        ? (tick_size / mid_price) * 10000.0f
        : 0.0f;

    const float c_as_bps = base_as_bps + vpin_slope_bps * fmaxf(0.0f, vpin_c - GATE_VPIN_HINGE);
    const float entropy_relax = (phi_c < GATE_RANGING_PHI_OU_MAX)
        ? fmaxf(GATE_MIN_ENTROPY_RELAX, 1.0f - GATE_RELAX_ALPHA * fmaxf(0.0f, entropy_c - GATE_ENTROPY_HINGE))
        : 1.0f;

    return fmaxf(tick_bps, 2.0f * c_as_bps * entropy_relax);
}

/**
 * Evaluates whether the top-of-book passes the dynamic Flow-Entropy-coupled spread gate.
 * Rejects ONLY if physical spread < 1 tick OR spread_bps < dynamic_min_spread_bps.
 */
inline bool evaluate_spread_entry_gate_f32(
    float best_bid,
    float best_ask,
    float tick_size,
    float vpin,
    float flow_entropy,
    float phi_ou,
    float* out_dynamic_min_spread_bps = nullptr,
    float* out_spread_bps = nullptr,
    float base_as_bps = GATE_BASE_AS_BPS,
    float vpin_slope_bps = GATE_VPIN_SLOPE_BPS
) noexcept {
    if (!std::isfinite(best_bid) || !std::isfinite(best_ask) || !std::isfinite(tick_size) ||
        best_bid <= 0.0f || best_ask <= best_bid || tick_size <= 0.0f) {
        if (out_dynamic_min_spread_bps != nullptr) *out_dynamic_min_spread_bps = 0.0f;
        if (out_spread_bps != nullptr) *out_spread_bps = 0.0f;
        return false;
    }
    const float mid = 0.5f * (best_bid + best_ask);
    const float spread_bps = compute_spread_bps_f32(best_bid, best_ask, mid);
    const float dyn_min_bps = compute_dynamic_min_spread_bps_f32(
        tick_size, mid, vpin, flow_entropy, phi_ou, base_as_bps, vpin_slope_bps
    );
    if (out_dynamic_min_spread_bps != nullptr) *out_dynamic_min_spread_bps = dyn_min_bps;
    if (out_spread_bps != nullptr) *out_spread_bps = spread_bps;

    const bool physical_one_tick = (best_ask - best_bid) >= (tick_size * 0.99f);
    // Tolerance 1e-4 bps prevents IEEE-754 Float32 division rounding from rejecting an exact 1-tick spread
    return physical_one_tick && (spread_bps + 1e-4f >= dyn_min_bps);
}

/**
 * Asset-specific adverse-selection spread floor calibration:
 * - Tier-1 ultra-liquid majors (0=BTC, 1=ETH): allow sub-0.10 bps (e.g. 0.06 bps on ETH) 1+ tick quotes
 * - Tier-1.5 major (4=BNB): tightened calm floor (~0.10 bps)
 * - Remaining universe: preserve default base_as_bps / vpin_slope_bps
 */
inline void compute_asset_spread_params_f32(
    int32_t sym,
    float default_base_as_bps,
    float default_vpin_slope_bps,
    float* out_base_as_bps,
    float* out_vpin_slope_bps
) noexcept {
    if (sym == 0 || sym == 1) {
        if (out_base_as_bps != nullptr) *out_base_as_bps = 0.033f;
        if (out_vpin_slope_bps != nullptr) *out_vpin_slope_bps = 0.04f;
    } else if (sym == 4) {
        if (out_base_as_bps != nullptr) *out_base_as_bps = 0.080f;
        if (out_vpin_slope_bps != nullptr) *out_vpin_slope_bps = 0.50f;
    } else {
        if (out_base_as_bps != nullptr) *out_base_as_bps = default_base_as_bps;
        if (out_vpin_slope_bps != nullptr) *out_vpin_slope_bps = default_vpin_slope_bps;
    }
}

/**
 * Regime-Aware Toxic Momentum Floor magnitude (bps):
 *   toxic_lead_floor_bps = 1.5f + 2.0f * (1.0f - vpin)
 * Low VPIN allows wider mean-reverting basis noise (up to 3.5 bps); high VPIN tightens toward 1.5 bps.
 */
inline float compute_toxic_lead_floor_bps_f32(float vpin) noexcept {
    const float vpin_c = clamp_unit_f32(vpin);
    return 1.5f + 2.0f * (1.0f - vpin_c);
}

/**
 * Signed effective lead drift threshold (bps) below which entry is blocked:
 * - ENTRY_REGIME_RANGING: -toxic_lead_floor_bps (passes when lead_drift_bps >= -toxic_lead_floor_bps)
 * - ENTRY_REGIME_TRENDING_UP / ENTRY_REGIME_AVALANCHE: 0.0f (strict lead_drift_bps > 0.0f)
 */
inline float compute_effective_lead_floor_bps_f32(EntryGateRegime regime, float vpin) noexcept {
    if (regime == ENTRY_REGIME_RANGING) {
        return -compute_toxic_lead_floor_bps_f32(vpin);
    }
    return 0.0f;
}

inline bool evaluate_lead_entry_gate_f32(
    EntryGateRegime regime,
    float lead_drift_bps,
    float vpin,
    float* out_effective_lead_floor_bps = nullptr
) noexcept {
    const float eff_floor = compute_effective_lead_floor_bps_f32(regime, vpin);
    if (out_effective_lead_floor_bps != nullptr) {
        *out_effective_lead_floor_bps = eff_floor;
    }
    if (!std::isfinite(lead_drift_bps)) {
        return false;
    }
    if (regime == ENTRY_REGIME_RANGING) {
        return lead_drift_bps >= eff_floor;
    }
    return lead_drift_bps > 0.0f;
}

/**
 * Widens calm RANGING lead tolerance down to -4.00 bps when OFI is non-negative/mildly neutral
 * so transient -3.49 bps ranging noise does not choke symbols like NEAR/USDT.
 */
inline bool evaluate_ranging_lead_entry_gate_f32(
    EntryGateRegime regime,
    float lead_drift_bps,
    float vpin,
    float ofi_norm,
    float* out_effective_lead_floor_bps = nullptr
) noexcept {
    float eff_floor = 0.0f;
    const bool base_ok = evaluate_lead_entry_gate_f32(regime, lead_drift_bps, vpin, &eff_floor);
    if (regime == ENTRY_REGIME_RANGING && vpin < 0.65f && ofi_norm >= -0.05f) {
        eff_floor = fminf(eff_floor, -4.00f);
        if (out_effective_lead_floor_bps != nullptr) {
            *out_effective_lead_floor_bps = eff_floor;
        }
        return std::isfinite(lead_drift_bps) && (lead_drift_bps >= eff_floor);
    }
    if (out_effective_lead_floor_bps != nullptr) {
        *out_effective_lead_floor_bps = eff_floor;
    }
    return base_ok;
}

/**
 * Caps fractional Kelly strictly below Bayesian win probability:
 *   f_kelly <= 0.50f * p_bayes
 */
inline float compute_capped_kelly_fraction_f32(float raw_kelly, float p_bayes) noexcept {
    const float p_c = clamp_unit_f32(p_bayes);
    const float raw_non_neg = (raw_kelly == raw_kelly) ? fmaxf(0.0f, raw_kelly) : 0.0f;
    return fminf(raw_non_neg, GATE_KELLY_P_BAYES_CAP * p_c);
}

inline int32_t compute_max_slots_for_equity(double equity_usdt) noexcept {
    return (equity_usdt >= GATE_TWO_SLOT_EQUITY_USDT) ? 2 : 1;
}

/**
 * Resolves Kelly Throttle vs MEXC $5.00 minNotional conflict:
 * - Enforces maxSlots = 1 below $11.40
 * - Requires equity >= $5.05 and free_usdt >= eff_min_notional (never produces (0.0, 5.00))
 * - Maps order notional = max(5.00, equity * slot_fraction) capped by available free cash
 * - Optionally floors by exchange step_size at exec_bid_px; if rounded notional < 5.00, returns 0.0
 */
inline double compute_clamped_kelly_notional(
    double equity_usdt,
    float raw_kelly,
    float p_bayes,
    float slot_fraction_hint,
    double free_usdt,
    double min_notional_usdt = GATE_MIN_ORDER_NOTIONAL_USDT,
    double step_size = 0.0,
    double exec_bid_px = 0.0
) noexcept {
    const double eff_min = (std::isfinite(min_notional_usdt) && min_notional_usdt > GATE_MIN_ORDER_NOTIONAL_USDT)
        ? min_notional_usdt
        : GATE_MIN_ORDER_NOTIONAL_USDT;
    if (!std::isfinite(equity_usdt) || !std::isfinite(free_usdt) ||
        equity_usdt < GATE_MIN_ELIGIBLE_EQUITY_USDT || free_usdt < eff_min - 1e-9) {
        return 0.0;
    }

    const int32_t max_slots = compute_max_slots_for_equity(equity_usdt);
    const float f_kelly = compute_capped_kelly_fraction_f32(raw_kelly, p_bayes);
    const float hint_non_neg = std::isfinite(slot_fraction_hint) ? fmaxf(0.0f, slot_fraction_hint) : 0.0f;
    const float max_slot_cap = (max_slots <= 1) ? 0.95f : (0.95f / static_cast<float>(max_slots));
    const float cap_frac = (hint_non_neg > 0.0f) ? fminf(hint_non_neg, max_slot_cap) : max_slot_cap;
    const float eff_slot_frac = (f_kelly > 0.0f) ? fminf(f_kelly, cap_frac) : cap_frac;

    const double target_notional = std::fmax(eff_min, equity_usdt * static_cast<double>(eff_slot_frac));
    const double cash_cap = (free_usdt * 0.98 >= eff_min) ? (free_usdt * 0.98) : free_usdt;
    double bounded_notional = std::fmin(cash_cap, target_notional);
    if (!std::isfinite(bounded_notional) || bounded_notional < eff_min - 1e-9) {
        return 0.0;
    }
    if (std::isfinite(step_size) && std::isfinite(exec_bid_px) && step_size > 0.0 && exec_bid_px > 0.0) {
        double qty = std::floor((bounded_notional / exec_bid_px) / step_size + 1e-9) * step_size;
        bounded_notional = qty * exec_bid_px;
        if (bounded_notional < eff_min - 1e-9) {
            const double min_qty = std::ceil((eff_min / exec_bid_px) / step_size - 1e-9) * step_size;
            const double min_step_notional = min_qty * exec_bid_px;
            if (std::isfinite(min_step_notional) && min_step_notional <= free_usdt + 1e-9 && min_step_notional >= eff_min - 1e-9) {
                bounded_notional = min_step_notional;
            } else {
                return 0.0;
            }
        }
    }
    return std::isfinite(bounded_notional) ? std::fmax(eff_min, bounded_notional) : 0.0;
}

} // namespace sovereign
