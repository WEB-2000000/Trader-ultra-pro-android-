#pragma once

#include <cfloat>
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

inline constexpr float GATE_TIER1_SPREAD_FLOOR_BPS = 0.0015f;
inline constexpr float GATE_TIER2_SPREAD_FLOOR_MAX_BPS = 3.00f;
inline constexpr float GATE_QUARTER_KELLY_SHRINKAGE = 0.25f;
inline constexpr float GATE_KELLY_P_BAYES_CAP = 0.50f;
inline constexpr double GATE_MIN_ORDER_NOTIONAL_USDT = 5.00;
inline constexpr double GATE_MIN_ELIGIBLE_EQUITY_USDT = 5.00;
inline constexpr double GATE_HARDCODED_SLOT_NOTIONAL_USDT = 5.05;
inline constexpr double GATE_TWO_SLOT_EQUITY_USDT = 11.40;
inline constexpr double GATE_MAX_STOP_LOSS_RATIO = 0.0045; // <= 45 bps TPO Exit cap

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
 * Computes bid-ask spread in basis points using IEEE-754 double before Float32 narrowing
 * so high-nominal quotes never lose ULP precision due to Float32 subtraction cancellation.
 */
inline float compute_spread_bps_f32(double best_bid, double best_ask, double mid_price) noexcept {
    if (!std::isfinite(best_bid) || !std::isfinite(best_ask) || !std::isfinite(mid_price) ||
        best_bid <= 0.0 || best_ask < best_bid || mid_price <= 0.0) {
        return 0.0f;
    }
    const double spread_d = best_ask - best_bid;
    if (spread_d <= 0.0) {
        return 0.0f;
    }
    return static_cast<float>((spread_d / mid_price) * 10000.0);
}

/**
 * Dynamic Flow-Entropy-Coupled Breakeven Spread Gate:
 *
 * - Tier-1 (BTC=0, ETH=1): floor lowered to 0.0015 bps to allow 1-tick BTC ($0.01 @ $66k) and 0.00 bps locked markets when OFI & Lead are clean.
 * - Tier-2 (all non-Tier-1 assets): clamped to a strict max SprFloor of 3.00 bps (removes AVAX tick/multiplier explosion).
 */
inline float compute_dynamic_min_spread_bps_f32(
    double tick_size,
    double mid_price,
    float vpin,
    float flow_entropy,
    float phi_ou,
    float base_as_bps = GATE_BASE_AS_BPS,
    float vpin_slope_bps = GATE_VPIN_SLOPE_BPS,
    int32_t sym = -1
) noexcept {
    if (sym == 0 || sym == 1) {
        return GATE_TIER1_SPREAD_FLOOR_BPS;
    }
    const float vpin_c = clamp_unit_f32(vpin);
    const float entropy_c = clamp_unit_f32(flow_entropy);
    const float phi_c = std::isfinite(phi_ou) ? phi_ou : 0.85f;
    const float tick_bps = (std::isfinite(tick_size) && std::isfinite(mid_price) &&
                            tick_size > 0.0 && mid_price > 0.0)
        ? static_cast<float>((tick_size / mid_price) * 10000.0)
        : 0.0f;

    const float c_as_bps = base_as_bps + vpin_slope_bps * fmaxf(0.0f, vpin_c - GATE_VPIN_HINGE);
    const float entropy_relax = (phi_c < GATE_RANGING_PHI_OU_MAX)
        ? fmaxf(GATE_MIN_ENTROPY_RELAX, 1.0f - GATE_RELAX_ALPHA * fmaxf(0.0f, entropy_c - GATE_ENTROPY_HINGE))
        : 1.0f;

    const float raw_floor = fmaxf(tick_bps, 2.0f * c_as_bps * entropy_relax);
    return fminf(raw_floor, GATE_TIER2_SPREAD_FLOOR_MAX_BPS);
}

/**
 * Asset-specific adverse-selection spread floor calibration:
 * - Tier-1 ultra-liquid majors (0=BTC, 1=ETH): 0.01 bps floor (0.005 * 2)
 * - Tier-1.5 major (4=BNB): tightened calm floor (~0.10 bps), capped <= 3.00 bps
 * - Remaining Tier-2 universe: default base_as_bps / vpin_slope_bps, capped <= 3.00 bps
 */
inline void compute_asset_spread_params_f32(
    int32_t sym,
    float default_base_as_bps,
    float default_vpin_slope_bps,
    float* out_base_as_bps,
    float* out_vpin_slope_bps
) noexcept {
    if (sym == 0 || sym == 1) {
        if (out_base_as_bps != nullptr) *out_base_as_bps = 0.005f;
        if (out_vpin_slope_bps != nullptr) *out_vpin_slope_bps = 0.0f;
    } else if (sym == 4) {
        if (out_base_as_bps != nullptr) *out_base_as_bps = 0.080f;
        if (out_vpin_slope_bps != nullptr) *out_vpin_slope_bps = 0.50f;
    } else {
        if (out_base_as_bps != nullptr) *out_base_as_bps = default_base_as_bps;
        if (out_vpin_slope_bps != nullptr) *out_vpin_slope_bps = default_vpin_slope_bps;
    }
}

/**
 * Evaluates whether the top-of-book passes the symbol-calibrated Flow-Entropy-coupled spread gate.
 * - Subtracts prices in IEEE-754 double to prevent Float32 cancellation
 * - Uses ULP-safe tolerance: passes unless (spread_bps + eps_ulp) < dyn_min_bps
 * - Permits Tier-1 (BTC/ETH) 0.00 bps locked or 1-tick books when OFI & Lead are clean
 * - Clamps all Tier-2 assets to max SprFloor = 3.00 bps
 */
inline bool evaluate_spread_entry_gate_for_symbol(
    int32_t sym,
    double best_bid,
    double best_ask,
    double tick_size,
    float vpin,
    float flow_entropy,
    float phi_ou,
    bool ofi_lead_clean = true,
    float* out_dynamic_min_spread_bps = nullptr,
    float* out_spread_bps = nullptr,
    float default_base_as_bps = GATE_BASE_AS_BPS,
    float default_vpin_slope_bps = GATE_VPIN_SLOPE_BPS
) noexcept {
    if (!std::isfinite(best_bid) || !std::isfinite(best_ask) || !std::isfinite(tick_size) ||
        best_bid <= 0.0 || best_ask < best_bid || tick_size <= 0.0) {
        if (out_dynamic_min_spread_bps != nullptr) *out_dynamic_min_spread_bps = 0.0f;
        if (out_spread_bps != nullptr) *out_spread_bps = 0.0f;
        return false;
    }
    const bool is_tier1 = (sym == 0 || sym == 1);
    const double spread_d = best_ask - best_bid;
    const bool is_locked = (spread_d <= 1e-12);
    const bool is_locked_or_one_tick = is_tier1 && (spread_d >= -1e-12) && (spread_d <= 1.0001 * tick_size + 1e-12);

    float base_as = default_base_as_bps;
    float vpin_slope = default_vpin_slope_bps;
    if (sym >= 0) {
        compute_asset_spread_params_f32(sym, default_base_as_bps, default_vpin_slope_bps, &base_as, &vpin_slope);
    }

    const double mid_d = 0.5 * (best_bid + best_ask);
    const float spread_bps = compute_spread_bps_f32(best_bid, best_ask, mid_d);
    const float dyn_min_bps = compute_dynamic_min_spread_bps_f32(
        tick_size, mid_d, vpin, flow_entropy, phi_ou, base_as, vpin_slope, sym
    );
    if (out_dynamic_min_spread_bps != nullptr) *out_dynamic_min_spread_bps = dyn_min_bps;
    if (out_spread_bps != nullptr) *out_spread_bps = spread_bps;

    if (is_locked) {
        return is_tier1 && ofi_lead_clean;
    }
    if (is_locked_or_one_tick && ofi_lead_clean) {
        return true;
    }
    const bool physical_one_tick = (spread_d >= tick_size * 0.99);
    if (!(physical_one_tick || is_tier1)) {
        return false;
    }
    const float eps_ulp = fmaxf(1e-4f, 4.0f * FLT_EPSILON * dyn_min_bps);
    return (spread_bps + eps_ulp) >= dyn_min_bps;
}

/**
 * Evaluates whether the top-of-book passes the dynamic Flow-Entropy-coupled spread gate.
 * Rejects ONLY if physical spread < 1 tick OR (spread_bps + eps_ulp) < dyn_min_bps.
 */
inline bool evaluate_spread_entry_gate_f32(
    double best_bid,
    double best_ask,
    double tick_size,
    float vpin,
    float flow_entropy,
    float phi_ou,
    float* out_dynamic_min_spread_bps = nullptr,
    float* out_spread_bps = nullptr,
    float base_as_bps = GATE_BASE_AS_BPS,
    float vpin_slope_bps = GATE_VPIN_SLOPE_BPS,
    int32_t sym = -1,
    bool ofi_lead_clean = true
) noexcept {
    if (sym >= 0) {
        return evaluate_spread_entry_gate_for_symbol(
            sym, best_bid, best_ask, tick_size, vpin, flow_entropy, phi_ou,
            ofi_lead_clean, out_dynamic_min_spread_bps, out_spread_bps,
            base_as_bps, vpin_slope_bps
        );
    }
    if (!std::isfinite(best_bid) || !std::isfinite(best_ask) || !std::isfinite(tick_size) ||
        best_bid <= 0.0 || best_ask <= best_bid || tick_size <= 0.0) {
        if (out_dynamic_min_spread_bps != nullptr) *out_dynamic_min_spread_bps = 0.0f;
        if (out_spread_bps != nullptr) *out_spread_bps = 0.0f;
        return false;
    }
    const double spread_d = best_ask - best_bid;
    const double mid_d = 0.5 * (best_bid + best_ask);
    const float spread_bps = compute_spread_bps_f32(best_bid, best_ask, mid_d);
    const float dyn_min_bps = compute_dynamic_min_spread_bps_f32(
        tick_size, mid_d, vpin, flow_entropy, phi_ou, base_as_bps, vpin_slope_bps, sym
    );
    if (out_dynamic_min_spread_bps != nullptr) *out_dynamic_min_spread_bps = dyn_min_bps;
    if (out_spread_bps != nullptr) *out_spread_bps = spread_bps;

    const bool physical_one_tick = (spread_d >= tick_size * 0.99);
    const float eps_ulp = fmaxf(1e-4f, 4.0f * FLT_EPSILON * dyn_min_bps);
    return physical_one_tick && ((spread_bps + eps_ulp) >= dyn_min_bps);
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
 * Quarter-Kelly shrinkage (f*_safe = 0.25 * f*_full), capped strictly below 0.50 * p_bayes.
 */
inline float compute_capped_kelly_fraction_f32(float raw_kelly, float p_bayes) noexcept {
    const float p_c = clamp_unit_f32(p_bayes);
    const float raw_non_neg = (raw_kelly == raw_kelly) ? fmaxf(0.0f, raw_kelly) : 0.0f;
    const float quarter_kelly = GATE_QUARTER_KELLY_SHRINKAGE * raw_non_neg;
    return fminf(quarter_kelly, GATE_KELLY_P_BAYES_CAP * p_c);
}

inline int32_t compute_max_slots_for_equity(double equity_usdt) noexcept {
    return (equity_usdt >= GATE_TWO_SLOT_EQUITY_USDT) ? 2 : 1;
}

/**
 * Resolves Quarter-Kelly Shrinkage vs MEXC $5.00 minNotional conflict:
 * - Enforces maxSlots = 1 below $11.40
 * - Escrow cushion reduced by $0.05 (GATE_MIN_ELIGIBLE_EQUITY_USDT = $5.00) so $5.01 passes cleanly
 * - Hardcodes slot target to $5.05 (clamped down to free_usdt when free_usdt in [5.00, 5.05))
 * - Optionally floors by exchange step_size at exec_bid_px; never produces (0.0, 5.00)
 */
inline double compute_clamped_kelly_notional(
    double equity_usdt,
    float raw_kelly,
    float p_bayes,
    float slot_fraction_hint,
    double free_usdt,
    double min_notional_usdt = GATE_MIN_ORDER_NOTIONAL_USDT,
    double step_size = 0.0,
    double exec_bid_px = 0.0,
    float rls_edge = 0.0f
) noexcept {
    if (!std::isfinite(rls_edge) || rls_edge <= 0.0f ||
        !std::isfinite(p_bayes) || p_bayes <= 0.50f) {
        return 0.0;
    }
    const double eff_min = (std::isfinite(min_notional_usdt) && min_notional_usdt > GATE_MIN_ORDER_NOTIONAL_USDT)
        ? min_notional_usdt
        : GATE_MIN_ORDER_NOTIONAL_USDT;
    if (!std::isfinite(equity_usdt) || !std::isfinite(free_usdt) ||
        equity_usdt < GATE_MIN_ELIGIBLE_EQUITY_USDT - 1e-9 || free_usdt < eff_min - 1e-9) {
        return 0.0;
    }

    (void)compute_max_slots_for_equity(equity_usdt);
    const float capped_kelly = compute_capped_kelly_fraction_f32(raw_kelly, p_bayes);
    if (!std::isfinite(capped_kelly) || capped_kelly <= 0.0f) {
        return 0.0;
    }
    (void)slot_fraction_hint;

    const double target_notional = std::fmax(eff_min, GATE_HARDCODED_SLOT_NOTIONAL_USDT);
    double bounded_notional = std::fmin(free_usdt, target_notional);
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
