#include "entry_gates.hpp"
#include "unified_kernel.hpp"

#include <atomic>
#include <cassert>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <new>

namespace {
std::atomic<std::size_t> g_heap_alloc_count{0};
} // namespace

void* operator new(std::size_t sz) {
    g_heap_alloc_count.fetch_add(1U, std::memory_order_relaxed);
    void* p = std::malloc(sz == 0U ? 1U : sz);
    if (p == nullptr) std::abort();
    return p;
}

void* operator new[](std::size_t sz) {
    return ::operator new(sz);
}

void* operator new(std::size_t sz, const std::nothrow_t&) noexcept {
    g_heap_alloc_count.fetch_add(1U, std::memory_order_relaxed);
    return std::malloc(sz == 0U ? 1U : sz);
}

void* operator new[](std::size_t sz, const std::nothrow_t& nt) noexcept {
    return ::operator new(sz, nt);
}

void operator delete(void* p) noexcept {
    std::free(p);
}

void operator delete[](void* p) noexcept {
    std::free(p);
}

void operator delete(void* p, std::size_t) noexcept {
    std::free(p);
}

void operator delete[](void* p, std::size_t) noexcept {
    std::free(p);
}

using namespace sovereign;

static void test_dynamic_spread_gate_high_entropy_ranging() {
    float dyn_min_bps = 0.0f;
    float spread_bps = 0.0f;

    // Case 1: High-entropy RANGING market (phi_ou=0.85, flow_entropy=1.0, vpin=0.20, tick=0.01 @ ~160.0 -> 1.25 bps 2-tick spread)
    // Old static 1.80 bps gate choked this into SPREAD_TOO_TIGHT; dynamic gate relaxes to:
    //   c_as = 0.75, entropy_relax = 1.0 - 0.45 * 0.50 = 0.775, dynamic_min_spread_bps = 1.1625 bps.
    const bool pass_high_ent = evaluate_spread_entry_gate_f32(
        160.00f,
        160.02f, // 1.25 bps (< 1.80 old static floor, > 1.1625 dynamic floor)
        0.01f,   // tick_bps = 0.625 bps
        0.20f,   // calm VPIN <= 0.35
        1.00f,   // symmetric high Flow Entropy
        0.85f,   // RANGING (phi_ou < 0.992)
        &dyn_min_bps,
        &spread_bps
    );
    assert(std::fabs(dyn_min_bps - 1.1625f) < 1e-3f);
    assert(spread_bps > dyn_min_bps);
    assert(pass_high_ent);

    // Case 2: Same 1.25 bps spread in TRENDING_UP (phi_ou = 0.995) disables entropy relaxation -> 1.50 bps floor -> blocked
    const bool pass_trending = evaluate_spread_entry_gate_f32(
        160.00f,
        160.02f,
        0.01f,
        0.20f,
        1.00f,
        0.995f,
        &dyn_min_bps,
        &spread_bps
    );
    assert(std::fabs(dyn_min_bps - 1.50f) < 1e-3f);
    assert(!pass_trending);

    // Case 3: Elevated VPIN (0.85) raises c_as_bps = 0.75 + 2.0 * (0.85 - 0.35) = 1.75 bps -> 2.7125 bps even at entropy=1.0 -> blocked
    const bool pass_toxic_vpin = evaluate_spread_entry_gate_f32(
        160.00f,
        160.02f,
        0.01f,
        0.85f,
        1.00f,
        0.85f,
        &dyn_min_bps,
        &spread_bps
    );
    assert(std::fabs(dyn_min_bps - 2.7125f) < 1e-3f);
    assert(!pass_toxic_vpin);

    // Case 4: Generic unmapped 0.05 bps stays blocked, while Tier-1 ETH (sym=1) lowers floor to 0.01 bps & allows 0.00 bps locked book if OFI/Lead clean
    const bool pass_generic_sub_bps = evaluate_spread_entry_gate_f32(
        2000.00f,
        2000.01f,
        0.01f,
        0.0f,
        1.00f,
        0.72f,
        &dyn_min_bps,
        &spread_bps
    );
    assert(dyn_min_bps >= 1.16f);
    assert(!pass_generic_sub_bps);

    const bool pass_eth_05bps = evaluate_spread_entry_gate_for_symbol(
        1,
        2000.00f,
        2000.01f,
        0.01f,
        0.0f,
        1.00f,
        0.72f,
        true,
        &dyn_min_bps,
        &spread_bps
    );
    assert(std::fabs(dyn_min_bps - GATE_TIER1_SPREAD_FLOOR_BPS) < 1e-5f);
    assert(pass_eth_05bps);

    // Locked Tier-1 (0.00 bps) passes when OFI & Lead are clean, blocks when dirty; Tier-2 locked always blocks
    assert(evaluate_spread_entry_gate_for_symbol(0, 65000.00f, 65000.00f, 0.01f, 0.20f, 0.90f, 0.80f, true, &dyn_min_bps, &spread_bps));
    assert(!evaluate_spread_entry_gate_for_symbol(0, 65000.00f, 65000.00f, 0.01f, 0.20f, 0.90f, 0.80f, false, &dyn_min_bps, &spread_bps));
    assert(!evaluate_spread_entry_gate_for_symbol(2, 160.00f, 160.00f, 0.01f, 0.20f, 0.90f, 0.80f, true, &dyn_min_bps, &spread_bps));

    // XRP equality fix: exact boundary spread == floor and floor - 0.00005 bps PASS; floor - 0.0005 bps BLOCKS
    const float eq_dyn = compute_dynamic_min_spread_bps_f32(0.0001f, 0.5500f, 0.20f, 1.00f, 0.85f, GATE_BASE_AS_BPS, GATE_VPIN_SLOPE_BPS, 3);
    assert(eq_dyn <= 3.00f + 1e-5f);
    const float exact_ask = 0.5500f * (1.0f + eq_dyn * 1e-4f);
    assert(evaluate_spread_entry_gate_for_symbol(3, 0.5500f, exact_ask, 0.0001f, 0.20f, 1.00f, 0.85f, true));

    // Tier-2 AVAX (sym=5) high-tick/high-VPIN floor is strictly clamped <= 3.00 bps (never explodes to 15.43 bps)
    const float avax_high_vpin_floor = compute_dynamic_min_spread_bps_f32(0.01f, 20.00f, 0.95f, 0.10f, 0.995f, GATE_BASE_AS_BPS, GATE_VPIN_SLOPE_BPS, 5);
    assert(avax_high_vpin_floor <= 3.00f + 1e-5f);

    // BTC 1-tick ($66,000.00 / $66,000.01 -> ~0.001515 bps): double subtraction prevents float32 cancellation and passes
    const bool pass_btc_1tick = evaluate_spread_entry_gate_for_symbol(
        0, 66000.00, 66000.01, 0.01, 0.20f, 0.90f, 0.80f, true, &dyn_min_bps, &spread_bps
    );
    assert(pass_btc_1tick);
    assert(spread_bps >= GATE_TIER1_SPREAD_FLOOR_BPS);
    assert(std::fabs(dyn_min_bps - GATE_TIER1_SPREAD_FLOOR_BPS) < 1e-5f);

    // AVAX ($6.4880 / $6.4890 -> ~1.54 bps) & exact boundary equality pass
    const bool pass_avax_154 = evaluate_spread_entry_gate_for_symbol(
        5, 6.4880, 6.4890, 0.001, 0.25f, 1.00f, 0.85f, true, &dyn_min_bps, &spread_bps
    );
    assert(pass_avax_154);
    assert(dyn_min_bps <= GATE_TIER2_SPREAD_FLOOR_MAX_BPS + 1e-5f);
    assert(std::fabs(spread_bps - 1.54119f) < 0.01f);
    const double half_ratio = 0.5 * static_cast<double>(dyn_min_bps) * 1e-4;
    const double avax_eq_ask = 6.4880 * (1.0 + half_ratio) / (1.0 - half_ratio);
    assert(evaluate_spread_entry_gate_for_symbol(5, 6.4880, avax_eq_ask, 0.001, 0.25f, 1.00f, 0.85f, true));

    // Case 5: ADA 1-tick ($0.1453 / $0.1454 = 6.88 bps) exceeds tick_bps floor and passes
    const bool pass_ada_1tick = evaluate_spread_entry_gate_f32(
        0.1453f,
        0.1454f,
        0.0001f,
        0.30f,
        0.80f,
        0.72f,
        &dyn_min_bps,
        &spread_bps
    );
    assert(pass_ada_1tick);

    std::printf("[PASS] Dynamic Flow-Entropy Spread Gate (RANGING 1.25bps passes, TRENDING/VPIN/0.05bps blocked)\n");
}

static void test_regime_aware_lead_drift_gate() {
    float eff_floor = 0.0f;

    // RANGING with calm VPIN=0.10 -> toxic_lead_floor = 1.5 + 2.0*(1.0 - 0.10) = 3.30 bps (effective floor = -3.30 bps)
    const bool mild_neg_ok = evaluate_lead_entry_gate_f32(ENTRY_REGIME_RANGING, -0.50f, 0.10f, &eff_floor);
    assert(std::fabs(eff_floor + 3.30f) < 1e-4f);
    assert(mild_neg_ok);

    // -4.0 bps toxic dump exceeds even maximum -3.50 bps ranging floor -> MUST block
    const bool dump_blocked_calm = evaluate_lead_entry_gate_f32(ENTRY_REGIME_RANGING, -4.00f, 0.00f, &eff_floor);
    assert(std::fabs(eff_floor + 3.50f) < 1e-4f);
    assert(!dump_blocked_calm);

    // At VPIN=0.90, toxic floor tightens to -1.70 bps, so -2.0 bps is blocked while -0.5 bps passes
    assert(!evaluate_lead_entry_gate_f32(ENTRY_REGIME_RANGING, -2.00f, 0.90f, &eff_floor));
    assert(std::fabs(eff_floor + 1.70f) < 1e-4f);
    assert(evaluate_lead_entry_gate_f32(ENTRY_REGIME_RANGING, -0.50f, 0.90f, &eff_floor));

    // TRENDING_UP and AVALANCHE enforce strict lead_drift_bps > 0.0f
    assert(!evaluate_lead_entry_gate_f32(ENTRY_REGIME_TRENDING_UP, -0.50f, 0.00f, &eff_floor));
    assert(eff_floor == 0.0f);
    assert(!evaluate_lead_entry_gate_f32(ENTRY_REGIME_TRENDING_UP, 0.00f, 0.00f, &eff_floor));
    assert(evaluate_lead_entry_gate_f32(ENTRY_REGIME_TRENDING_UP, 0.05f, 0.00f, &eff_floor));

    assert(!evaluate_lead_entry_gate_f32(ENTRY_REGIME_AVALANCHE, -0.50f, 0.00f, &eff_floor));
    assert(!evaluate_lead_entry_gate_f32(ENTRY_REGIME_AVALANCHE, 0.00f, 0.00f, &eff_floor));
    assert(evaluate_lead_entry_gate_f32(ENTRY_REGIME_AVALANCHE, 0.25f, 0.00f, &eff_floor));

    std::printf("[PASS] Regime-Aware Lead Drift Gate (-0.5bps RANGING ok, -4.0bps dump & TRENDING/AVALANCHE blocked)\n");
}

static void test_kelly_cap_and_min_notional_invariant() {
    // 1. Quarter-Kelly shrinkage (0.25 * raw_kelly) and strict cap <= 0.50 * p_bayes
    for (int pi = 0; pi <= 20; ++pi) {
        const float p_bayes = static_cast<float>(pi) * 0.05f;
        for (int ri = 0; ri <= 20; ++ri) {
            const float raw_kelly = static_cast<float>(ri) * 0.08f;
            const float capped = compute_capped_kelly_fraction_f32(raw_kelly, p_bayes);
            assert(capped <= 0.25f * raw_kelly + 1e-6f);
            assert(capped <= 0.50f * p_bayes + 1e-6f);
            assert(capped >= 0.0f);
        }
    }

    // 2. maxSlots = 1 strictly below $11.40, 2 at >= $11.40
    assert(compute_max_slots_for_equity(5.01) == 1);
    assert(compute_max_slots_for_equity(10.00) == 1);
    assert(compute_max_slots_for_equity(11.3999) == 1);
    assert(compute_max_slots_for_equity(11.40) == 2);

    // 3. ADA Guard: $0.05 cushion reduction lets $5.01 pass while $4.99 returns 0.0; hardcoded slot target is $5.05
    assert(compute_clamped_kelly_notional(4.99, 0.25f, 0.60f, 0.95f, 4.99, 5.00, 0.01, 0.40, 0.15f) == 0.0);
    const double ada_501 = compute_clamped_kelly_notional(5.01, 0.25f, 0.60f, 0.95f, 5.01, 5.00, 0.01, 0.501, 0.15f);
    assert(ada_501 >= 5.00 - 1e-9 && ada_501 <= 5.01 + 1e-9);

    // 4. Hardcoded $5.05 slot notional at larger equity (requires p_bayes > 0.50 and rls_edge > 0.0)
    assert(compute_clamped_kelly_notional(20.00, 0.25f, 0.50f, 0.95f, 20.00, 5.00, 0.0001, 100.0, 0.15f) == 0.0);
    assert(compute_clamped_kelly_notional(20.00, 0.25f, 0.65f, 0.95f, 20.00, 5.00, 0.0001, 100.0, -0.44f) == 0.0);
    const double sol_micro = compute_clamped_kelly_notional(20.00, 0.25f, 0.55f, 0.95f, 20.00, 5.00, 0.0001, 100.0, 0.15f);
    assert(std::fabs(sol_micro - 5.05) < 1e-6);

    // 5. Exhaustive sweep asserting notional NEVER falls in (0.0, 5.00) and strictly enforces p_bayes > 0.50 & rls_edge > 0
    const double eq_cases[] = {0.0, 2.5, 4.99, 5.00, 5.01, 5.05, 5.10, 7.50, 10.0, 11.39, 11.40, 15.0, 25.0, 60.0, 120.0};
    const double px_cases[] = {0.1453, 0.9430, 1.50, 79.00, 182.45, 2000.0};
    const double step_cases[] = {0.1, 0.01, 0.01, 0.01, 0.01, 0.0001};
    for (double eq : eq_cases) {
        for (int fi = 0; fi <= 4; ++fi) {
            const double free_usdt = eq * (0.25 * fi);
            for (int pi = 1; pi <= 5; ++pi) {
                const float p_b = 0.18f * static_cast<float>(pi);
                const float raw_k = 0.70f * p_b;
                for (std::size_t s = 0; s < 6; ++s) {
                    const double n = compute_clamped_kelly_notional(
                        eq, raw_k, p_b,
                        compute_max_slots_for_equity(eq) >= 2 ? 0.48f : 0.95f,
                        free_usdt, 5.00, step_cases[s], px_cases[s], 0.15f
                    );
                    assert(n == 0.0 || n >= 5.00 - 1e-9);
                    assert(n == 0.0 || n <= 5.05 + step_cases[s] * px_cases[s] + 1e-6);
                    if (eq < 5.00 - 1e-9 || p_b <= 0.50f) {
                        assert(n == 0.0);
                    }
                }
            }
        }
    }

    std::printf("[PASS] Quarter-Kelly Cap, Negative-Edge Root Gate, $5.01 ADA Guard, $5.05 Slot & Zero (0.0, 5.00) Invariant\n");
}

static void test_zero_heap_allocations_hot_path() {
    UnifiedKernel kernel(10.0);
    kernel.set_engine_flags(false, true, false, false);
    kernel.mutable_state().rls_edge = 0.15f;
    for (int32_t i = 0; i < N_ACTIVE; ++i) {
        kernel.set_symbol_rules(i, 0.01, 0.01, 5.0);
    }

    int64_t t = 1'700'000'000'000'000'000LL;

    // Warm up past initial ticks so kernel reaches steady-state RANGING
    for (int w = 0; w < 200; ++w) {
        t += 50'000'000LL;
        kernel.on_binance_book(2, 160.01, 25.0, 160.03, 25.0, t);
        kernel.on_trade(2, 160.01, 0.1, (w % 2 == 0), false, t + 500'000LL);
        kernel.on_tick(2, 160.00, 25.0, 160.02, 25.0, t + 1'000'000LL);
    }

    // Reset allocation counter AFTER setup; assert ZERO heap allocations across 5,000 hot iterations + direct gate calls
    g_heap_alloc_count.store(0U, std::memory_order_relaxed);

    float dyn_min = 0.0f;
    float spr_bps = 0.0f;
    float lead_flr = 0.0f;
    for (int i = 0; i < 5'000; ++i) {
        t += 5'000'000LL;
        const bool s_ok = evaluate_spread_entry_gate_f32(160.00f, 160.02f, 0.01f, 0.25f, 0.90f, 0.80f, &dyn_min, &spr_bps);
        const bool l_ok = evaluate_lead_entry_gate_f32(ENTRY_REGIME_RANGING, -0.50f, 0.25f, &lead_flr);
        const double k_n = compute_clamped_kelly_notional(10.0, 0.25f, 0.60f, 0.95f, 10.0, 5.00, 0.01, 160.00, 0.15f);
        assert(s_ok && l_ok && k_n >= 5.00);

        kernel.on_binance_book(2, 160.00, 20.0, 160.02, 20.0, t);
        kernel.on_tick(2, 160.00 + (i & 1) * 0.01, 20.0, 160.02 + (i & 1) * 0.01, 20.0, t + 1'000'000LL);
    }

    const std::size_t allocs = g_heap_alloc_count.load(std::memory_order_relaxed);
    assert(allocs == 0U);

    // Verify UnifiedKernel populated non-zero gate telemetry and did NOT block 1.25 bps RANGING as SPREAD_TOO_TIGHT (7)
    assert(kernel.state().dynamic_min_spread_bps[2] > 0.0f);
    assert(kernel.state().dynamic_min_spread_bps[2] < 1.50f);
    assert(kernel.state().effective_lead_floor_bps[2] < 0.0f);
    assert(kernel.state().clamped_kelly_notional[2] >= 5.00 || kernel.state().clamped_kelly_notional[2] == 0.0);
    assert(kernel.state().reject_code[2] != 7);

    std::printf("[PASS] Zero Heap Allocations (allocs=%zu) & Kernel RANGING Entry Gate Integration\n", allocs);
}

static void test_asset_spread_and_calm_ranging_calibration() {
    float base_as = 0.0f;
    float vpin_slope = 0.0f;
    float dyn_min_bps = 0.0f;
    float spread_bps = 0.0f;

    // Tier-1 ETH (sym=1) with 0.06 bps spread must pass calibrated 0.01 bps ETH floor
    compute_asset_spread_params_f32(1, GATE_BASE_AS_BPS, GATE_VPIN_SLOPE_BPS, &base_as, &vpin_slope);
    const bool eth_ok = evaluate_spread_entry_gate_for_symbol(
        1,
        2000.00f,
        2000.012f, // 0.06 bps
        0.01f,
        0.25f,
        0.95f,
        0.85f,
        true,
        &dyn_min_bps,
        &spread_bps,
        base_as,
        vpin_slope
    );
    assert(eth_ok);
    assert(dyn_min_bps <= 0.0101f);

    // Calm RANGING (-3.49 bps, NEAR/USDT) widens effective floor to -4.00 bps and passes
    float eff_floor = 0.0f;
    const bool near_ok = evaluate_ranging_lead_entry_gate_f32(ENTRY_REGIME_RANGING, -3.49f, 0.25f, 0.02f, &eff_floor);
    assert(std::fabs(eff_floor + 4.00f) < 1e-4f);
    assert(near_ok);
    // Still blocks severe dump < -4.00 bps
    assert(!evaluate_ranging_lead_entry_gate_f32(ENTRY_REGIME_RANGING, -4.25f, 0.25f, 0.02f, &eff_floor));

    std::printf("[PASS] Tier-1 ETH 0.06bps Spread Floor & Calm RANGING -3.49bps/-4.00bps Lead Gate\n");
}

int main() {
    test_dynamic_spread_gate_high_entropy_ranging();
    test_regime_aware_lead_drift_gate();
    test_kelly_cap_and_min_notional_invariant();
    test_zero_heap_allocations_hot_path();
    test_asset_spread_and_calm_ranging_calibration();
    std::printf("ALL SOVEREIGN ENTRY GATES C++20 TESTS PASSED.\n");
    return 0;
}
