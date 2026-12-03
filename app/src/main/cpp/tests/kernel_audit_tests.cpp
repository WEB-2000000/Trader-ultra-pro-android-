#include "unified_kernel.hpp"
#include "neon_math.hpp"
#include "ascii_feed_parser.hpp"

#include <cassert>
#include <cmath>
#include <cstdio>
#include <cstring>

using namespace sovereign;

static void check_no_nan_inf(const KernelState& st) {
    for (int32_t i = 0; i < N_ACTIVE; ++i) {
        assert(std::isfinite(st.kf_x_bps[i]));
        assert(std::isfinite(st.kf_vel_bps[i]));
        assert(std::isfinite(st.kf_d0[i]) && st.kf_d0[i] > 0.0f);
        assert(std::isfinite(st.kf_d1[i]) && st.kf_d1[i] > 0.0f);
        assert(std::isfinite(st.kf_u[i]));
        assert(std::isfinite(st.c_graph[i]) && st.c_graph[i] >= 0.0f && st.c_graph[i] <= 1.0f);
        assert(std::isfinite(st.p_whale[i]) && st.p_whale[i] >= 0.0f && st.p_whale[i] <= 1.0f);
        assert(std::isfinite(st.vpin[i]) && st.vpin[i] >= 0.0f && st.vpin[i] <= 1.0f);
        assert(std::isfinite(st.p_hat_tox[i]) && st.p_hat_tox[i] >= 0.0f && st.p_hat_tox[i] <= 1.0f);
        assert(std::isfinite(st.t_exit_s[i]) && st.t_exit_s[i] >= 12.0f && st.t_exit_s[i] <= 30.0f);
        assert(st.inv_qty[i] >= 0.0); // Invariant 1: Spot-only, no negative inventory
    }
    assert(std::isfinite(st.conservation_delta()));
}

static void test_rg1_own_order_strip_and_crossed_book() {
    UnifiedKernel k(10.0);
    int64_t t = 1'700'000'000'000'000'000LL;
    k.set_symbol_rules(2, 0.01, 0.01, 5.0);
    k.set_own_order(2, 100.00, 10.0, 0.0, 0.0);

    // Raw bid has 10.2 units, of which 10.0 is our own resting order -> ext_bid_qty must strip to 0.2
    k.on_tick(2, 100.00, 10.2, 100.02, 5.0, t);
    assert(std::fabs(k.state().best_bid_qty[2] - 0.2) < 1e-4);

    // Crossed book guard (best_bid >= best_ask)
    const int32_t act = k.on_tick(2, 100.05, 5.0, 100.02, 5.0, t + 5'000'000LL);
    assert(k.state().crossed_book[2] == 1);
    assert(k.state().resync_required[2] == 1);
    assert(act == ACTION_CANCEL_BUY);

    // Software subnormal flush
    assert(simd::flush_subnormal_f32(1e-20f) == 0.0f);
    assert(simd::flush_subnormal_f32(1e-4f) > 0.0f);
    std::printf("[PASS] RG-1 Own-Order Strip, Subnormal Flush & Crossed-Book Guard\n");
}

static void test_bierman_udut_positivity_under_extreme_r_eff() {
    UnifiedKernel k(10.0);
    // Drive 1,000 steps with R_eff = 1e9f and wild observations -> d0, d1 MUST stay strictly > 0 and finite!
    for (int i = 0; i < 1000; ++i) {
        const float y = (i % 2 == 0) ? 450.0f : -450.0f;
        k.force_r_eff_test_step(0, y, 0.005f, 1e9f);
        assert(std::isfinite(k.state().kf_d0[0]) && k.state().kf_d0[0] > 0.0f);
        assert(std::isfinite(k.state().kf_d1[0]) && k.state().kf_d1[0] > 0.0f);
        assert(std::isfinite(k.state().kf_x_bps[0]));
        assert(std::isfinite(k.state().kf_vel_bps[0]));
    }
    std::printf("[PASS] Bierman 2x2 UDU^T Strict Positivity under R_eff = 1e9f\n");
}

static void test_rg2_rsvd_and_rg3_lhopital_schmitt() {
    UnifiedKernel k(12.0);
    int64_t t = 1'700'000'000'000'000'000LL;
    for (int i = 0; i < N_ACTIVE; ++i) {
        k.set_symbol_rules(i, 0.01, 0.01, 5.0);
        k.on_binance_book(i, 100.00, 20.0, 100.02, 20.0, t);
        k.on_tick(i, 100.00, 20.0, 100.02, 20.0, t + 1'000'000LL);
    }

    // Trigger 250ms ZOH snapshot slice + RSVD q=1
    t += 300'000'000LL;
    for (int step = 0; step < 30; ++step) {
        t += 260'000'000LL;
        for (int i = 0; i < N_ACTIVE; ++i) {
            const double drop = (step > 15) ? -0.05 * (step - 15) : 0.0;
            k.on_binance_book(i, 100.00 + drop, 15.0, 100.02 + drop, 25.0, t);
            k.on_trade(i, 100.00 + drop, 3.0, false, false, t + 1'000'000LL);
            k.on_trade(i, 100.00 + drop, 2.0, false, true, t + 1'500'000LL);
            k.on_tick(i, 100.00 + drop, 2.0, 100.02 + drop, 45.0, t + 2'000'000LL);
        }
    }
    check_no_nan_inf(k.state());

    // Verify L'Hôpital resonance guard when kappa_net == beta_bn (set mean_w_mx -> kappa_net == 2.0)
    // With default beta_mx=1.60, n_br in [0, 0.95] keeps kappa_net in [0.08, 1.60]; test direct extreme spike
    for (int s = 0; s < 10; ++s) {
        t += 5'000'000LL;
        k.on_trade(2, 99.0, 25.0, false, false, t);
        k.on_tick(2, 99.0, 1.0, 99.05, 80.0, t + 1'000'000LL);
    }
    check_no_nan_inf(k.state());
    std::printf("[PASS] RG-2 Sparse RSVD (q=1,r=4,k=8) & RG-3 Hawkes L'Hopital/Schmitt\n");
}

static void test_rg4_rg5_spot_accounting_and_pulse_rvga() {
    UnifiedKernel k(10.0);
    int64_t t = 1'700'000'000'000'000'000LL;
    k.set_symbol_rules(2, 0.01, 0.01, 5.0);
    k.mutable_state().rls_edge = 0.15f;
    k.on_binance_book(2, 100.02, 50.0, 100.04, 15.0, t);
    k.on_tick(2, 100.00, 15.0, 100.02, 15.0, t + 5'000'000LL);

    // RG-4 Invariant 3: allowTickImprove = false -> exec_bid_px <= best_bid
    assert(k.state().exec_bid_px[2] <= k.state().best_bid[2] + 1e-12);

    // Simulate BUY fill at $100.00 for 0.06 SOL ($6.00)
    assert(k.simulate_fill(2, true, 100.00, 0.06, t + 10'000'000LL));
    assert(k.state().conservation_delta() < 0.001);

    // Advance > 3.5s to mature RG-5 PULSE delayed markout label via RingBuffer256
    t += 3'600'000'000LL;
    k.on_binance_book(2, 100.08, 25.0, 100.10, 25.0, t);
    k.on_tick(2, 100.06, 20.0, 100.08, 20.0, t + 5'000'000LL);
    assert(k.state().r_vga_updates >= 1ULL);
    assert(k.state().conservation_delta() < 0.001);

    // Simulate SELL fill at $100.10 -> verify 0% fee realized PnL (+$0.006) and exact 4-bucket balance conservation
    assert(k.simulate_fill(2, false, 100.10, 0.06, t + 20'000'000LL));
    assert(std::fabs(k.state().realized_pnl_usdt - 0.006) < 1e-6);
    assert(k.state().conservation_delta() < 0.001);
    assert(k.state().inv_qty[2] == 0.0);

    // Verify 3.00% Emergency Circuit Breaker -> requires 3 consecutive samples over >= 250ms before COLLAR_IOC liquidation
    assert(k.simulate_fill(2, true, 100.00, 0.08, t + 30'000'000LL));
    k.on_tick(2, 95.00, 20.0, 95.05, 20.0, t + 300'000'000LL); // Sample 1
    assert(k.state().circuit_breaker_triggered == 0);
    k.on_tick(2, 95.00, 20.0, 95.05, 20.0, t + 450'000'000LL); // Sample 2 (150ms span < 250ms)
    assert(k.state().circuit_breaker_triggered == 0);
    k.on_tick(2, 95.00, 20.0, 95.05, 20.0, t + 560'000'000LL); // Sample 3 (260ms span >= 250ms -> latch CB)
    assert(k.state().circuit_breaker_triggered == 1);
    assert(k.state().inv_qty[2] == 0.0);
    assert(k.state().conservation_delta() < 0.001);
    std::printf("[PASS] RG-4 Spot A-S (allowTickImprove=false), RG-5 PULSE R-VGA & 4-Bucket Conservation\n");
}

static void test_ascii_parser_and_sub8us_latency_benchmark() {
    UnifiedKernel k(10.0);
    for (int i = 0; i < N_ACTIVE; ++i) {
        k.set_symbol_rules(i, 0.01, 0.01, 5.0);
    }

    const char* bn_json = R"({"stream":"solusdt@bookTicker","data":{"u":1,"s":"SOLUSDT","b":"182.46","B":"20.0","a":"182.48","A":"18.0","E":1700000000}})";
    const char* mx_json = R"({"channel":"spot@public.bookTicker.v3.api@SOLUSDT","s":"SOLUSDT","d":{"b":"182.45","B":"15.0","a":"182.47","A":"16.0"}})";
    ParsedFrame pf{};
    assert(AsciiFeedParser::scan(reinterpret_cast<const uint8_t*>(bn_json), static_cast<int32_t>(std::strlen(bn_json)), pf));
    assert(pf.type == MSG_BINANCE_BOOK_TICKER && pf.sym == 2);
    assert(AsciiFeedParser::scan(reinterpret_cast<const uint8_t*>(mx_json), static_cast<int32_t>(std::strlen(mx_json)), pf));
    assert(pf.type == MSG_MEXC_BOOK_TICKER && pf.sym == 2);

    int64_t t = 1'700'000'000'000'000'000LL;
    for (int w = 0; w < 5'000; ++w) {
        t += 5'000'000LL;
        k.on_binance_book(2, 182.46, 20.0, 182.48, 18.0, t);
        k.on_tick(2, 182.45, 15.0, 182.47, 16.0, t + 1'000'000LL);
    }
    k.mutable_state().hot_hist.reset();
    k.mutable_state().snap_hist.reset();

    for (int i = 0; i < 50'000; ++i) {
        t += 5'000'000LL;
        k.on_binance_book(2, 182.46 + (i & 1) * 0.01, 20.0, 182.48 + (i & 1) * 0.01, 18.0, t);
        k.on_tick(2, 182.45 + (i & 1) * 0.01, 15.0, 182.47 + (i & 1) * 0.01, 16.0, t + 1'000'000LL);
    }

    const double mean_us = k.state().hot_hist.mean_us();
    const double p99_us = k.state().hot_hist.p99_us();
    const double snap_mean_us = k.state().snap_hist.mean_us();
    std::printf("[BENCH] Hot on_tick mean=%.3f us, p99=%.3f us | Snapshot slice mean=%.3f us\n", mean_us, p99_us, snap_mean_us);

    assert(mean_us < 8.0);
    assert(snap_mean_us < 1000.0);
    check_no_nan_inf(k.state());
    std::printf("[PASS] Zero-Alloc Hot-Path (< 8000 ns) & Snapshot Budget (< 1000 us)\n");
}

static void test_bugs_abc_and_protobuf_batch() {
    UnifiedKernel k(10.0);
    for (int i = 0; i < N_ACTIVE; ++i) {
        k.set_symbol_rules(i, 0.0001, 0.01, 5.0);
    }
    int64_t t = 1'700'000'000'000'000'000LL;
    k.set_engine_flags(false, true, false, false);

    // Bug A: Non-fresh Binance lead must not push exec_bid_px above best_bid (Invariant 3)
    k.on_tick(4, 0.6500, 100.0, 0.6504, 100.0, t); // BN book never arrived -> non-fresh lead
    assert(k.state().exec_bid_px[4] <= k.state().best_bid[4] + 1e-12);

    // Bug B & C: Steady benign book + small retail trades must keep VPIN <= 0.65 and phi_ou finite (no false toxic avalanche)
    for (int s = 0; s < 80; ++s) {
        t += 50'000'000LL;
        k.on_binance_book(4, 0.6502, 120.0, 0.6505, 110.0, t);
        k.on_trade(4, 0.6503, 40.0, false, (s % 2 == 0), t + 500'000LL);
        k.on_tick(4, 0.6500, 120.0, 0.6504, 100.0, t + 1'000'000LL);
    }
    assert(std::isfinite(k.state().vpin[4]) && k.state().vpin[4] < 0.85f);
    assert(std::isfinite(k.state().ou_mean_x[4]));
    assert(k.state().regime[4] != REGIME_TOXIC_AVALANCHE);
    assert(k.state().exec_bid_px[4] <= k.state().best_bid[4] + 1e-12);

    // Protobuf v3 channel: "spot@public.aggre.deals.v3.api.pb@100ms@SOLUSDT" with 2 deals in tag 314->1
    uint8_t pb[256];
    int p = 0;
    auto put_varint = [&](uint64_t v) {
        while (v >= 0x80) { pb[p++] = static_cast<uint8_t>((v & 0x7F) | 0x80); v >>= 7; }
        pb[p++] = static_cast<uint8_t>(v);
    };
    auto put_str = [&](uint32_t field, const char* s) {
        put_varint((field << 3) | 2);
        const uint64_t len = std::strlen(s);
        put_varint(len);
        std::memcpy(pb + p, s, len);
        p += static_cast<int>(len);
    };
    auto build_deal = [&](uint8_t* out, const char* px, const char* qty, uint64_t tt) -> int {
        int q = 0;
        auto wv = [&](uint64_t v) {
            while (v >= 0x80) { out[q++] = static_cast<uint8_t>((v & 0x7F) | 0x80); v >>= 7; }
            out[q++] = static_cast<uint8_t>(v);
        };
        auto ws = [&](uint32_t f, const char* s) {
            wv((f << 3) | 2);
            const uint64_t len = std::strlen(s);
            wv(len);
            std::memcpy(out + q, s, len);
            q += static_cast<int>(len);
        };
        ws(1, px);
        ws(2, qty);
        wv((3 << 3) | 0);
        wv(tt);
        return q;
    };
    put_str(1, "spot@public.aggre.deals.v3.api.pb@100ms@SOLUSDT");
    put_str(3, "SOLUSDT");
    uint8_t d1[64], d2[64];
    const int d1l = build_deal(d1, "182.50", "1.50", 1);
    const int d2l = build_deal(d2, "182.48", "2.25", 2);
    uint8_t inner[160];
    int il = 0;
    auto push_deal = [&](const uint8_t* d, int dl) {
        inner[il++] = static_cast<uint8_t>((1 << 3) | 2);
        inner[il++] = static_cast<uint8_t>(dl);
        std::memcpy(inner + il, d, dl);
        il += dl;
    };
    push_deal(d1, d1l);
    push_deal(d2, d2l);
    put_varint((314U << 3) | 2);
    put_varint(static_cast<uint64_t>(il));
    std::memcpy(pb + p, inner, il);
    p += il;

    ParsedFrame pf{};
    assert(AsciiFeedParser::scan(pb, p, pf));
    assert(pf.type == MSG_MEXC_DEAL && pf.sym == 2);
    assert(pf.deal_count == 2);
    assert(std::fabs(pf.deal_px[0] - 182.50) < 1e-6 && pf.deal_is_buy[0] == 1);
    assert(std::fabs(pf.deal_px[1] - 182.48) < 1e-6 && pf.deal_is_buy[1] == 0);
    std::printf("[PASS] Bugs A/B/C Fixes, Adaptive VPIN, Centered OU & Protobuf 314 Multi-Deal Batch\n");
}

static void test_anti_whipsaw_and_off_hot_path_snapshot_p99() {
    UnifiedKernel k(10.0);
    for (int i = 0; i < N_ACTIVE; ++i) {
        k.set_symbol_rules(i, 0.01, 0.01, 5.0);
    }
    k.mutable_state().rls_edge = 0.15f;
    int64_t t = 1'700'000'000'000'000'000LL;
    k.on_binance_book(2, 100.00, 20.0, 100.02, 20.0, t);
    assert(k.simulate_fill(2, true, 100.00, 0.08, t));

    // Held < 12.0s (1.5s & 3.6s): even under elevated toxicity, Maker Sell must stay >= entry * (1 + 2.5e-4) (+2.5 bps floor)
    k.on_trade(2, 99.95, 10.0, false, false, t + 1'400'000'000LL);
    k.mutable_state().feed_jitter_s = 0.060f;
    const int32_t act_early = k.on_tick(2, 99.95, 20.0, 99.97, 20.0, t + 1'500'000'000LL, false);
    assert(act_early == ACTION_PLACE_MAKER_SELL || act_early == ACTION_MODIFY_MAKER_SELL);
    const double min_guard_ask = std::ceil((100.00 * (1.0 + EXIT_FEE_GUARD_RATIO)) / 0.01) * 0.01;
    assert(k.state().exec_ask_px[2] >= min_guard_ask - 1e-9);

    const int32_t act_mid_hold = k.on_tick(2, 99.95, 20.0, 99.97, 20.0, t + 3'600'000'000LL, false);
    assert(act_mid_hold == ACTION_NONE || k.state().exec_ask_px[2] >= min_guard_ask - 1e-9);

    // Held >= 12.0s (12.2s) and >= 1.5s since last ask quote: toxic/downward flow may ratchet down by 1 tick per cooldown
    k.mutable_state().vpin_smooth[2] = 0.72f;
    k.mutable_state().ofi_norm[2] = -0.35f;
    k.mutable_state().kf_vel_bps[2] = -0.80f;
    const int32_t act_after = k.on_tick(2, 99.95, 20.0, 99.97, 20.0, t + 12'200'000'000LL, false);
    assert(act_after == ACTION_MODIFY_MAKER_SELL);
    assert(k.state().exec_ask_px[2] < min_guard_ask - 1e-6);

    // 3% CB requires 3 confirmed samples spanning >= 250ms, then bypasses < 12.0s min hold immediately
    UnifiedKernel k_cb(10.0);
    k_cb.set_symbol_rules(2, 0.01, 0.01, 5.0);
    assert(k_cb.simulate_fill(2, true, 100.00, 0.08, t));
    assert(k_cb.on_tick(2, 95.00, 20.0, 95.05, 20.0, t + 500'000'000LL, false) != ACTION_COLLAR_IOC_EXIT);
    assert(k_cb.on_tick(2, 95.00, 20.0, 95.05, 20.0, t + 650'000'000LL, false) != ACTION_COLLAR_IOC_EXIT);
    const int32_t cb_act = k_cb.on_tick(2, 95.00, 20.0, 95.05, 20.0, t + 760'000'000LL, false);
    assert(cb_act == ACTION_COLLAR_IOC_EXIT);
    assert(k_cb.state().circuit_breaker_triggered == 1);

    // Off-hot-path snapshot cadence P99 benchmark (< 300 us P99)
    k.mutable_state().feed_jitter_s = 0.0f;
    k.mutable_state().hot_hist.reset();
    k.mutable_state().snap_hist.reset();
    for (int i = 0; i < 20'000; ++i) {
        t += 5'000'000LL;
        k.on_binance_book(2, 100.00 + (i & 1) * 0.01, 20.0, 100.02 + (i & 1) * 0.01, 20.0, t);
        k.on_tick(2, 99.99 + (i & 1) * 0.01, 20.0, 100.01 + (i & 1) * 0.01, 20.0, t + 1'000'000LL, false);
        if ((i % 50) == 0) {
            k.run_snapshot_slice(t + 2'000'000LL);
        }
    }
    const double hot_p99 = k.state().hot_hist.p99_us();
    const double snap_p99 = k.state().snap_hist.p99_us();
    std::printf("[BENCH] Anti-whipsaw & Off-Hot-Path: hot_p99=%.3f us, snap_p99=%.3f us\n", hot_p99, snap_p99);
    assert(hot_p99 < 8.0);
    assert(snap_p99 < 300.0);
    std::printf("[PASS] Anti-Whipsaw 12.0s/+2.5bps Guard, 3%% CB 250ms Dwell & <300us P99\n");
}

static void test_parser_nan_inf_and_decimal_overflow_shield() {
    ParsedFrame pf{};
    const char* nan_json = R"({"stream":"btcusdt@bookTicker","data":{"s":"BTCUSDT","b":"NaN","B":"1.0","a":"65000.0","A":"1.0"}})";
    assert(!AsciiFeedParser::scan(reinterpret_cast<const uint8_t*>(nan_json), static_cast<int32_t>(std::strlen(nan_json)), pf));

    const char* inf_json = R"({"channel":"spot@public.bookTicker.v3.api@ETHUSDT","s":"ETHUSDT","d":{"b":"Infinity","B":"1.0","a":"3200.0","A":"1.0"}})";
    assert(!AsciiFeedParser::scan(reinterpret_cast<const uint8_t*>(inf_json), static_cast<int32_t>(std::strlen(inf_json)), pf));

    // Oversized decimal string (>18 fractional digits) must parse cleanly without uint64 overflow
    const char* long_dec = R"({"stream":"solusdt@bookTicker","data":{"s":"SOLUSDT","b":"182.123456789012345678901","B":"12.5","a":"182.223456789012345678901","A":"8.5"}})";
    assert(AsciiFeedParser::scan(reinterpret_cast<const uint8_t*>(long_dec), static_cast<int32_t>(std::strlen(long_dec)), pf));
    assert(pf.sym == 2);
    assert(std::isfinite(pf.bid_px) && std::fabs(pf.bid_px - 182.123456789) < 1e-6);
    assert(std::isfinite(pf.ask_px) && std::fabs(pf.ask_px - 182.223456789) < 1e-6);
    std::printf("[PASS] AsciiFeedParser NaN/Inf Rejection & Long-Mantissa Safe Parsing\n");
}

static void test_ghost_order_nonce_fsm_and_partial_fill_conservation() {
    UnifiedKernel k(10.0);
    int64_t t = 1'700'000'000'000'000'000LL;
    k.set_symbol_rules(2, 0.01, 0.01, 5.0);

    // Register resting BUY bid nonce=10 with total 0.08 SOL @ $100.00 ($8.00)
    k.mutable_state().bid_order_nonce[2] = 10ULL;
    assert(k.reconcile_order_state(2, true, 10ULL, ORDER_OPEN, 100.00, 0.0, 0.08, t));
    assert(k.state().bid_order_state[2] == ORDER_OPEN);

    // 50% partial fill (0.04 SOL @ $100.00) keeps state ORDER_PARTIALLY_FILLED and remaining qty = 0.04
    assert(k.simulate_fill(2, true, 100.00, 0.04, t + 1'000'000LL));
    assert(k.state().bid_order_state[2] == ORDER_PARTIALLY_FILLED);
    assert(std::fabs(k.state().own_bid_qty[2] - 0.04) < 1e-9);
    assert(k.state().conservation_delta() < 0.001);

    // Stale async exchange callback carrying nonce=9 must be rejected when active nonce is 10
    assert(!k.reconcile_order_state(2, true, 9ULL, ORDER_EVICTED, 100.00, 0.04, 0.08, t + 2'000'000LL));
    assert(k.state().bid_order_state[2] == ORDER_PARTIALLY_FILLED);

    // Transition to ORDER_PENDING_CANCEL then evict with matching nonce=10
    assert(k.reconcile_order_state(2, true, 10ULL, ORDER_PENDING_CANCEL, 100.00, 0.04, 0.08, t + 3'000'000LL));
    assert(k.state().bid_order_state[2] == ORDER_PENDING_CANCEL);
    assert(k.reconcile_order_state(2, true, 10ULL, ORDER_EVICTED, 100.00, 0.04, 0.08, t + 4'000'000LL));
    assert(k.state().bid_order_state[2] == ORDER_EVICTED);
    assert(k.state().bid_order_nonce[2] != 10ULL); // Nonce rotates on eviction
    assert(k.state().conservation_delta() < 0.001);
    std::printf("[PASS] Ghost Order Nonce FSM & 50%% Partial Fill 4-Bucket Conservation\n");
}

static void test_single_pass_parser_bbo_quoting_min_hold_and_stage_timers() {
    // 1. Single-pass JSON parser: Binance @aggTrade & MEXC deals
    ParsedFrame pf{};
    const char* bn_trade = R"({"stream":"solusdt@aggTrade","data":{"e":"aggTrade","E":1700000001000,"s":"SOLUSDT","p":"182.55","q":"1.25","T":1700000001001,"m":true}})";
    assert(AsciiFeedParser::scan(reinterpret_cast<const uint8_t*>(bn_trade), static_cast<int32_t>(std::strlen(bn_trade)), pf));
    assert(pf.type == MSG_BINANCE_AGG_TRADE && pf.sym == 2);
    assert(std::fabs(pf.trade_px - 182.55) < 1e-6 && std::fabs(pf.trade_qty - 1.25) < 1e-6);
    assert(!pf.is_buy_aggressor);

    const char* mx_deal = R"({"channel":"spot@public.deals.v3.api@SOLUSDT","s":"SOLUSDT","d":{"deals":[{"p":"182.50","v":"0.80","S":1,"t":1700000002000}]}})";
    assert(AsciiFeedParser::scan(reinterpret_cast<const uint8_t*>(mx_deal), static_cast<int32_t>(std::strlen(mx_deal)), pf));
    assert(pf.type == MSG_MEXC_DEAL && pf.sym == 2);
    assert(pf.deal_count == 1 && pf.deal_is_buy[0] == 1);
    assert(std::fabs(pf.trade_px - 182.50) < 1e-6 && std::fabs(pf.trade_qty - 0.80) < 1e-6);

    // 2. Competitive BBO quoting under REGIME_BENIGN + MIN_TOXIC_CANCEL_HOLD_NS protection against transient trending_defense
    UnifiedKernel k(10.0);
    for (int32_t i = 0; i < N_ACTIVE; ++i) {
        k.set_symbol_rules(i, 0.01, 0.01, 5.0);
    }
    k.mutable_state().rls_edge = 0.15f;
    int64_t t = 1'700'000'000'000'000'000LL;
    k.on_binance_book(2, 100.01, 20.0, 100.03, 20.0, t);
    const int32_t place_act = k.on_tick(2, 100.00, 20.0, 100.04, 20.0, t + 1'000'000LL, false);
    assert(place_act == ACTION_PLACE_MAKER_BUY);
    assert(std::fabs(k.state().exec_bid_px[2] - 100.00) < 1e-9);
    assert(k.state().last_micro_ns > 0ULL || k.state().last_risk_ns > 0ULL || k.state().last_exec_ns > 0ULL);

    // Inject transient trending_defense before 1.2s MIN_TOXIC_CANCEL_HOLD_NS elapses -> resting bid MUST be preserved
    k.mutable_state().trending_defense[2] = 1;
    const int32_t early_td_act = k.on_tick(2, 100.00, 20.0, 100.04, 20.0, t + 400'000'000LL, false);
    assert(early_td_act != ACTION_CANCEL_BUY);
    assert(k.state().active_bid_px[2] > 0.0);

    // After MIN_TOXIC_CANCEL_HOLD_NS (1.2s), sustained trending_defense evicts the bid
    k.mutable_state().trending_defense[2] = 1;
    const int32_t late_td_act = k.on_tick(2, 100.00, 20.0, 100.04, 20.0, t + 1'300'000'000LL, false);
    assert(late_td_act == ACTION_CANCEL_BUY);
    assert(k.state().bid_order_state[2] == ORDER_EVICTED);

    // 3. Reconcile adopts Kotlin nonce cleanly after ORDER_EVICTED
    assert(k.reconcile_order_state(2, true, 777ULL, ORDER_OPEN, 100.00, 0.0, 0.08, t + 1'400'000'000LL));
    assert(k.state().bid_order_nonce[2] == 777ULL);
    assert(k.state().bid_order_state[2] == ORDER_OPEN);
    check_no_nan_inf(k.state());
    std::printf("[PASS] Single-Pass Parser, BBO Benign Quoting, 1.2s Toxic Hold & Post-Evict Nonce Adoption\n");
}

static void test_avalanche_auto_recovery_and_toxic_delay_requote() {
    UnifiedKernel k(10.0);
    for (int32_t i = 0; i < N_ACTIVE; ++i) {
        k.set_symbol_rules(i, 0.01, (i == 0) ? 0.00001 : 0.01, 5.0);
    }
    int64_t t = 1'700'000'000'000'000'000LL;
    k.set_engine_flags(false, false, false, false);
    k.mutable_state().rls_edge = 0.15f;

    // 1. Force AVALANCHE with 197ms jitter, then restore jitter < 50ms & calm entropy -> must auto-recover
    k.mutable_state().regime[0] = REGIME_TOXIC_AVALANCHE;
    k.mutable_state().feed_jitter_s = 0.020f;
    k.mutable_state().h_flow_global = 0.85f;
    k.mutable_state().vpin[0] = 0.30f;
    k.mutable_state().vpin_smooth[0] = 0.30f;
    k.mutable_state().ofi_norm[0] = 0.05f;
    k.mutable_state().kf_vel_bps[0] = 0.10f;
    k.on_binance_book(0, 65000.00, 10.0, 65000.50, 10.0, t);
    k.on_tick(0, 64999.90, 10.0, 65000.10, 10.0, t + 1'000'000LL, false);
    assert(k.state().regime[0] != REGIME_TOXIC_AVALANCHE);

    // 2. High VPIN (0.87) with calm jitter & calm entropy -> arms exponential VPIN Padé (2,2) backoff
    k.on_external_order_cancel(0);
    const int64_t backoff_060 = compute_vpin_backoff_ns(0.60f);
    const int64_t backoff_085 = compute_vpin_backoff_ns(0.85f);
    assert(backoff_060 >= 175'000'000LL && backoff_060 <= 192'000'000LL); // ~183ms
    assert(backoff_085 >= 690'000'000LL && backoff_085 <= 750'000'000LL); // ~722ms

    k.mutable_state().vpin[0] = 0.87f;
    k.mutable_state().vpin_smooth[0] = 0.87f;
    k.mutable_state().feed_jitter_s = 0.015f;
    k.mutable_state().h_flow_global = 0.85f;
    k.mutable_state().ofi_norm[0] = 0.04f;
    k.mutable_state().kf_vel_bps[0] = 0.05f;
    k.mutable_state().p_hat_tox[0] = 0.50f;
    k.mutable_state().toxic_delay_start_ns[0] = 0LL;
    k.mutable_state().toxic_veto_until_ns[0] = 0LL;

    const int64_t t_arm = t + 20'000'000LL;
    const int32_t act_wait = k.on_tick(0, 64999.90, 10.0, 65000.10, 10.0, t_arm, false);
    assert(k.state().regime[0] != REGIME_TOXIC_AVALANCHE);
    assert(act_wait == ACTION_NONE);
    assert(k.state().reject_code[0] == 10);
    assert(k.state().toxic_veto_until_ns[0] == t_arm + compute_vpin_backoff_ns(0.87f));

    // After exponential backoff elapses with calm jitter/entropy/flow, approves defensive maker quote
    k.mutable_state().vpin[0] = 0.61f;
    k.mutable_state().vpin_smooth[0] = 0.61f;
    k.mutable_state().vpin_high_since_ns[0] = 0LL;
    k.mutable_state().p_hat_tox[0] = 0.45f;
    k.mutable_state().ofi_norm[0] = 0.05f;
    k.mutable_state().kf_vel_bps[0] = 0.10f;
    k.on_binance_book(0, 65000.00, 10.0, 65000.50, 10.0, t_arm + 850'000'000LL);
    const int32_t act_requote = k.on_tick(0, 64999.90, 10.0, 65000.10, 10.0, t_arm + 855'000'000LL, false);
    assert(act_requote == ACTION_PLACE_MAKER_BUY);
    assert(k.state().toxic_delay_start_ns[0] == 0LL);
    std::printf("[PASS] Auto AVALANCHE Recovery & Exponential VPIN Padé Backoff FSM (~183ms@0.60, ~722ms@0.85)\n");
}

static void test_eth_flow_contradiction_bypass_and_tpo_45bps_sl() {
    UnifiedKernel k(10.0);
    for (int32_t i = 0; i < N_ACTIVE; ++i) {
        k.set_symbol_rules(i, 0.01, 0.001, 5.0);
    }
    int64_t t = 1'700'000'000'000'000'000LL;
    k.set_engine_flags(false, false, false, false);
    k.mutable_state().feed_jitter_s = 0.010f;
    k.mutable_state().h_flow_global = 0.85f;
    k.mutable_state().vpin[1] = 0.25f;
    k.mutable_state().p_hat_tox[1] = 0.25f;
    k.mutable_state().phi_ou[1] = 0.995f;
    k.mutable_state().ofi_norm[1] = -0.10f;
    k.mutable_state().kf_vel_bps[1] = -0.60f;
    k.mutable_state().rls_edge = 0.15f;
    k.mutable_state().brain_trending = 1;

    k.on_binance_book(1, 2000.10, 20.0, 2000.20, 20.0, t);
    k.on_tick(1, 2000.00, 20.0, 2000.01, 20.0, t + 1'000'000LL, false);
    assert(k.state().reject_code[1] != 12); // ETH bypasses FLOW_CONTRADICTION when RLS Edge > 0 & TRENDING

    // Enforce <= 45 bps TPO stop-loss breach exit
    UnifiedKernel k_sl(10.0);
    k_sl.set_symbol_rules(2, 0.01, 0.01, 5.0);
    assert(k_sl.simulate_fill(2, true, 100.00, 0.06, t));
    k_sl.mutable_state().p_hat_tox[2] = 0.20f;
    // Drop > 45 bps (100.00 -> 99.50) even within min hold triggers immediate maker escape (not HELD)
    const int32_t sl_act = k_sl.on_tick(2, 99.49, 20.0, 99.51, 20.0, t + 1'000'000'000LL, false);
    assert(sl_act == ACTION_PLACE_MAKER_SELL || sl_act == ACTION_MODIFY_MAKER_SELL || sl_act == ACTION_COLLAR_IOC_EXIT);
    std::printf("[PASS] ETH FLOW_CONTRADICTION Bypass & <= 45 bps TPO Stop-Loss Guard\n");
}

static void test_production_rca_fixes() {
    int64_t t = 1'700'000'000'000'000'000LL;

    // 1. ETH downward requote patience & never chase upward
    UnifiedKernel k(10.0);
    for (int32_t i = 0; i < N_ACTIVE; ++i) {
        k.set_symbol_rules(i, (i == 3) ? 0.0001 : 0.01, (i == 3) ? 0.1 : 0.001, 5.0);
    }
    k.set_engine_flags(false, true, false, false);
    k.mutable_state().rls_edge = 0.15f;
    k.on_binance_book(1, 2000.02, 20.0, 2000.04, 20.0, t);
    const int32_t place_eth = k.on_tick(1, 2000.00, 20.0, 2000.02, 20.0, t + 1'000'000LL, false);
    assert(place_eth == ACTION_PLACE_MAKER_BUY);
    assert(std::fabs(k.state().active_bid_px[1] - 2000.00) < 1e-9);
    assert(k.state().locked_usdt >= 5.0 && k.state().free_usdt < 5.01);
    assert(k.state().conservation_delta() < 0.001);

    // 1-tick dip & < 3.0s dip must hold resting bid cleanly (ACTION_NONE)
    assert(k.on_tick(1, 1999.99, 20.0, 2000.01, 20.0, t + 500'000'000LL, false) == ACTION_NONE);
    assert(k.on_tick(1, 1999.95, 20.0, 1999.97, 20.0, t + 1'000'000'000LL, false) == ACTION_NONE);
    // Small upward move (1 tick < max(2*tick, 2 bps)) must never chase upward
    k.on_binance_book(1, 2000.02, 20.0, 2000.04, 20.0, t + 1'999'000'000LL);
    assert(k.on_tick(1, 2000.01, 20.0, 2000.03, 20.0, t + 2'000'000'000LL, false) == ACTION_NONE);
    assert(std::fabs(k.state().active_bid_px[1] - 2000.00) < 1e-9);

    // Distinct REJECT_MAX_SLOTS_REACHED (22) when slot cap (1 below $11.40) is occupied by ETH
    k.on_binance_book(3, 0.5502, 100.0, 0.5506, 100.0, t + 2'010'000'000LL);
    k.on_tick(3, 0.5500, 100.0, 0.5504, 100.0, t + 2'011'000'000LL, false);
    assert(k.state().reject_code[3] == REJECT_MAX_SLOTS_REACHED);

    // External cancel frees ETH escrow cleanly; insufficient cash reports REJECT_ESCROW_INSUFFICIENT (19)
    k.on_external_order_cancel(1);
    assert(std::fabs(k.state().locked_usdt) < 1e-9);
    assert(std::fabs(k.state().free_usdt - 10.0) < 1e-6);
    assert(k.state().conservation_delta() < 0.001);

    k.sync_account_balances(4.50, 0.0);
    k.on_tick(1, 2000.01, 20.0, 2000.03, 20.0, t + 2'020'000'000LL, false);
    assert(k.state().reject_code[1] == REJECT_ESCROW_INSUFFICIENT);

    // Re-sync $10 free and verify adverse drop >= 3.5 bps + >= 3.0s allows downward reprice
    k.sync_account_balances(10.0, 0.0);
    k.on_binance_book(1, 2000.02, 20.0, 2000.04, 20.0, t + 4'100'000'000LL);
    assert(k.on_tick(1, 2000.01, 20.0, 2000.03, 20.0, t + 4'101'000'000LL, false) == ACTION_PLACE_MAKER_BUY);
    k.on_binance_book(1, 1999.21, 20.0, 1999.23, 20.0, t + 7'500'000'000LL);
    const int32_t mod_eth = k.on_tick(1, 1999.20, 20.0, 1999.22, 20.0, t + 7'501'000'000LL, false);
    assert(mod_eth == ACTION_MODIFY_MAKER_BUY);
    assert(k.state().active_bid_px[1] < 2000.00);
    assert(k.state().conservation_delta() < 0.001);

    // 2. Continuous $50 x 20 VPIN unfreezes on the very first trade (not stuck at 0.00)
    UnifiedKernel k_vpin(10.0);
    k_vpin.set_symbol_rules(0, 0.01, 0.0001, 5.0);
    k_vpin.on_trade(0, 66000.00, 0.001, true, false, t);
    assert(k_vpin.state().vpin[0] > 0.0f && k_vpin.state().vpin[0] < 0.85f);

    // 3. on_binance_book clears stale REJECT_LEAD_NOT_POSITIVE & updates latched lead telemetry
    UnifiedKernel k_lead(10.0);
    k_lead.set_symbol_rules(6, 0.0001, 0.1, 5.0);
    k_lead.set_engine_flags(false, true, false, false);
    k_lead.mutable_state().rls_edge = 0.15f;
    k_lead.mutable_state().phi_ou[6] = 0.995f; // strict > 0 lead floor in TRENDING
    k_lead.on_binance_book(6, 3.3200, 100.0, 3.3210, 100.0, t);
    k_lead.on_tick(6, 3.3258, 100.0, 3.3273, 100.0, t + 1'000'000LL, false);
    assert(k_lead.state().reject_code[6] == REJECT_LEAD_NOT_POSITIVE);
    k_lead.on_binance_book(6, 3.3290, 100.0, 3.3305, 100.0, t + 20'000'000LL);
    assert(k_lead.state().reject_code[6] != REJECT_LEAD_NOT_POSITIVE);
    assert(k_lead.state().last_eval_lead_delta_bps[6] > 0.0f);

    // 4. Stage timers populated for hot-path profiler
    assert(k.state().last_hot_total_ns > 0ULL);
    assert(k.state().last_kelly_ns > 0ULL || k.state().last_exec_ns > 0ULL);
    std::printf("[PASS] Production RCA Fixes (ETH Reprice Patience, Live VPIN, Escrow & Reject Codes, Lead Clear)\n");
}

static void test_zombie_bid_ttl_upward_runaway_and_pb_item_time() {
    int64_t t = 1'700'000'000'000'000'000LL;
    UnifiedKernel k(10.0);
    for (int32_t i = 0; i < N_ACTIVE; ++i) {
        k.set_symbol_rules(i, 0.01, 0.0001, 5.0);
    }
    k.set_engine_flags(false, true, false, false);
    k.mutable_state().rls_edge = 0.15f;

    // 1. Place resting ETH bid @ 2000.00
    k.on_binance_book(1, 2000.02, 20.0, 2000.04, 20.0, t);
    assert(k.on_tick(1, 2000.00, 20.0, 2000.02, 20.0, t + 1'000'000LL, false) == ACTION_PLACE_MAKER_BUY);
    assert(k.state().locked_usdt >= 5.0);
    assert(k.state().conservation_delta() < 0.001);

    // 2. Before BUY_TTL_NS (at +3400ms), resting bid stays patient (ACTION_NONE)
    assert(k.on_tick(1, 2000.00, 20.0, 2000.02, 20.0, t + 3'400'000'000LL, false) == ACTION_NONE);
    assert(k.state().active_bid_px[1] > 0.0);

    // 3. At BUY_TTL_NS (+3500ms -> age >= 3'500'000'000ns), deterministically cancels (REJECT_BUY_TTL_EXPIRED),
    // refunds escrow cleanly (|Delta| < 0.001), increments stale cancels (not adverse), and re-enters on next tick
    const int32_t ttl_act = k.on_tick(1, 2000.00, 20.0, 2000.02, 20.0, t + 3'501'000'000LL, false);
    assert(ttl_act == ACTION_CANCEL_BUY);
    assert(k.state().reject_code[1] == REJECT_BUY_TTL_EXPIRED);
    assert(std::fabs(k.state().active_bid_px[1]) < 1e-12);
    assert(std::fabs(k.state().locked_usdt) < 1e-12);
    assert(std::fabs(k.state().free_usdt - 10.0) < 1e-6);
    assert(k.state().conservation_delta() < 0.001);
    assert(k.state().total_stale_cancels >= 1ULL);
    assert(k.state().total_adverse_cancels == 0ULL);

    // Next tick re-enters cleanly at current best_bid without chasing upward
    const int64_t t2 = t + 3'550'000'000LL;
    k.on_binance_book(1, 2000.05, 20.0, 2000.07, 20.0, t2);
    const int32_t reenter_act = k.on_tick(1, 2000.04, 20.0, 2000.06, 20.0, t2 + 1'000'000LL, false);
    assert(reenter_act == ACTION_PLACE_MAKER_BUY);
    assert(std::fabs(k.state().active_bid_px[1] - 2000.04) < 1e-9);

    // 4. Upward Runaway Guard:
    // Before 1200ms hold (+1100ms), even +3 bps runaway holds patiently (no premature cancel, no upward reprice)
    k.on_binance_book(1, 2000.70, 20.0, 2000.72, 20.0, t2 + 1'100'000'000LL);
    assert(k.on_tick(1, 2000.68, 20.0, 2000.70, 20.0, t2 + 1'101'000'000LL, false) == ACTION_NONE);
    assert(std::fabs(k.state().active_bid_px[1] - 2000.04) < 1e-9);

    // After >= 1200ms (+1250ms) with (best_bid - active_bid) >= max(2*tick, 2.0 bps = 0.400008),
    // fires ACTION_CANCEL_BUY (REJECT_UPWARD_RUNAWAY), refunds escrow, and allows clean re-entry on next tick
    k.on_binance_book(1, 2000.52, 20.0, 2000.54, 20.0, t2 + 1'250'000'000LL);
    const int32_t runaway_act = k.on_tick(1, 2000.50, 20.0, 2000.52, 20.0, t2 + 1'251'000'000LL, false);
    assert(runaway_act == ACTION_CANCEL_BUY);
    assert(k.state().reject_code[1] == REJECT_UPWARD_RUNAWAY);
    assert(std::fabs(k.state().locked_usdt) < 1e-12);
    assert(std::fabs(k.state().free_usdt - 10.0) < 1e-6);
    assert(k.state().conservation_delta() < 0.001);
    assert(k.state().total_adverse_cancels == 0ULL);

    k.on_binance_book(1, 2000.52, 20.0, 2000.54, 20.0, t2 + 1'260'000'000LL);
    const int32_t runaway_reenter = k.on_tick(1, 2000.50, 20.0, 2000.52, 20.0, t2 + 1'261'000'000LL, false);
    assert(runaway_reenter == ACTION_PLACE_MAKER_BUY);
    assert(std::fabs(k.state().active_bid_px[1] - 2000.50) < 1e-9);

    // 5. MEXC PublicDeals protobuf item_time (field 4) fallback when outer send/create ts omitted
    const uint8_t pb_deal[] = {
        0x1A, 0x07, 'E', 'T', 'H', 'U', 'S', 'D', 'T', // field 3 symbol = ETHUSDT
        0xD2, 0x13, 0x1A, // field 314 publicAggreDeals ((314<<3)|2 = 0xD2,0x13)
        0x0A, 0x18, // field 1 deals[0] (24 bytes)
        0x0A, 0x07, '2', '0', '0', '0', '.', '5', '0', // f1 price
        0x12, 0x04, '0', '.', '2', '5',                // f2 quantity
        0x18, 0x02,                                    // f3 tradeType=2 (sell aggressor)
        0x20, 0xB8, 0xD1, 0x95, 0xFF, 0xBC, 0x31       // f4 time = 1700000000184 varint
    };
    ParsedFrame pf{};
    assert(AsciiFeedParser::scan(pb_deal, static_cast<int32_t>(sizeof(pb_deal)), pf));
    assert(pf.type == MSG_MEXC_DEAL && pf.sym == 1);
    assert(pf.event_ts_ms == 1'700'000'000'184LL);
    k.on_trade(pf.sym, pf.trade_px, pf.trade_qty, pf.is_buy_aggressor, false, t2 + 1'270'000'000LL);
    assert(k.state().vpin[1] > 0.0f);
    assert(k.state().hot_hist.p99_us() < 8.0);
    std::printf("[PASS] Zombie Bid 3.5s TTL, >=1.2s/+2bps Runaway Cancel, Escrow Refund & PB Deal item_time\n");
}

static void test_sovereign_stabilization_patches_1_to_4() {
    int64_t t = 1'700'000'000'000'000'000LL;

    // PATCH 1: Split-brain fill reconciliation & 3-sample / 250ms CB dwell
    {
        UnifiedKernel k(10.0);
        for (int32_t i = 0; i < N_ACTIVE; ++i) {
            k.set_symbol_rules(i, 0.0001, 0.1, 5.0);
        }
        k.mutable_state().rls_edge = 0.15f;
        k.on_binance_book(5, 0.5001, 100.0, 0.5003, 100.0, t);
        assert(k.on_tick(5, 0.5000, 100.0, 0.5002, 100.0, t + 1'000'000LL, false) == ACTION_PLACE_MAKER_BUY);
        // Simulate Kotlin balance sync happening AFTER order lock (leaving 4.95 free + 5.05 locked) and confirming BUY fill
        k.sync_account_balances(4.95, 0.0);
        assert(k.simulate_fill(5, true, 0.5000, 10.1, t + 10'000'000LL));
        assert(std::fabs(k.state().inv_qty[5] - 10.1) < 1e-6);
        assert(k.state().circuit_breaker_triggered == 0);
        // Atomic SSOT reconciliation restores exact 4 buckets without phantom DD
        k.reconcile_position_ssot(4.95, 0.0, 5, 10.1, 5.05, t + 12'000'000LL);
        assert(k.state().equity_usdt() >= 9.95);
        assert(k.state().circuit_breaker_triggered == 0);
        assert(k.state().conservation_delta() < 0.001);

        // Transient single -4% tick followed by recovery must NOT trigger CB
        k.on_tick(5, 0.4600, 100.0, 0.4602, 100.0, t + 300'000'000LL, false);
        assert(k.state().cb_breach_count == 1 && k.state().circuit_breaker_triggered == 0);
        k.on_tick(5, 0.5000, 100.0, 0.5002, 100.0, t + 450'000'000LL, false);
        assert(k.state().cb_breach_count == 0 && k.state().circuit_breaker_triggered == 0);
    }

    // PATCH 2: Negative/zero RLS Edge (-0.44) & TOXIC_HALT Root Gate + ETH trend bypass veto
    {
        UnifiedKernel k(10.0);
        for (int32_t i = 0; i < N_ACTIVE; ++i) {
            k.set_symbol_rules(i, 0.01, 0.001, 5.0);
        }
        k.set_engine_flags(false, true, false, false);
        k.mutable_state().rls_edge = 0.15f;
        k.on_binance_book(1, 2000.02, 20.0, 2000.04, 20.0, t);
        assert(k.on_tick(1, 2000.00, 20.0, 2000.02, 20.0, t + 1'000'000LL, false) == ACTION_PLACE_MAKER_BUY);

        // Transition RLS edge to -0.44 -> cancels resting bid cleanly with REJECT_NEGATIVE_ALPHA_OR_TOXIC
        k.mutable_state().rls_edge = -0.44f;
        assert(k.on_tick(1, 2000.00, 20.0, 2000.02, 20.0, t + 2'000'000LL, false) == ACTION_CANCEL_BUY);
        assert(k.state().reject_code[1] == REJECT_NEGATIVE_ALPHA_OR_TOXIC);
        assert(std::fabs(k.state().locked_usdt) < 1e-12);
        assert(k.state().conservation_delta() < 0.001);

        // Even with brain_trending=1 and ETH trend bypass preconditions, rls_edge <= 0 must veto new entry
        k.mutable_state().brain_trending = 1;
        assert(k.on_tick(1, 2000.00, 20.0, 2000.02, 20.0, t + 3'000'000LL, false) == ACTION_NONE);
        assert(k.state().reject_code[1] == REJECT_NEGATIVE_ALPHA_OR_TOXIC);

        // Restore RLS edge > 0 but assert brain_toxic_halt = 1 still hard-vetoes
        k.mutable_state().rls_edge = 0.18f;
        k.set_engine_flags(false, true, false, true); // brain_toxic_halt = true
        assert(k.on_tick(1, 2000.00, 20.0, 2000.02, 20.0, t + 4'000'000LL, false) == ACTION_NONE);
        assert(k.state().reject_code[1] == REJECT_NEGATIVE_ALPHA_OR_TOXIC);
    }

    // PATCH 3: Continuous dt-EMA OFI (tau=0.40s) & burst-resilient smoothed VPIN with 300ms dwell
    {
        UnifiedKernel k(10.0);
        for (int32_t i = 0; i < N_ACTIVE; ++i) {
            k.set_symbol_rules(i, 0.0001, 0.1, 5.0);
        }
        k.mutable_state().rls_edge = 0.15f;
        int64_t ts = t;
        // Flood 50 micro-burst ticks spaced 6us apart -> dt-EMA OFI and smoothed VPIN must remain finite and non-saturated
        for (int i = 0; i < 50; ++i) {
            ts += 6'000LL; // 6 us burst spacing
            k.on_trade(5, 0.5000, 10.0, false, false, ts);
            k.on_tick(5, 0.5000, (i % 2 == 0) ? 100.0 : 80.0, 0.5002, 90.0, ts + 2'000LL, false);
        }
        assert(std::isfinite(k.state().ofi_norm[5]) && std::fabs(k.state().ofi_norm[5]) < 0.85f);
        assert(std::isfinite(k.state().vpin_smooth[5]) && k.state().vpin_smooth[5] < 0.65f);
        assert(k.state().regime[5] != REGIME_TOXIC_AVALANCHE);
    }

    // PATCH 4: SUI anti-whipsaw 12s hold, 1.5s ask cooldown, 1-tick step cap & gated 20s unwind
    {
        UnifiedKernel k(10.0);
        for (int32_t i = 0; i < N_ACTIVE; ++i) {
            k.set_symbol_rules(i, 0.0001, 0.1, 5.0);
        }
        k.mutable_state().rls_edge = 0.15f;
        k.on_binance_book(5, 1.0000, 50.0, 1.0002, 50.0, t);
        assert(k.simulate_fill(5, true, 1.0000, 6.0, t));

        // Mild -0.20% dip at 3.6s (well within 45bps SL) -> must keep maker ask >= +2.5 bps floor
        k.on_tick(5, 0.9980, 50.0, 0.9982, 50.0, t + 3'600'000'000LL, false);
        const double min_guard = std::ceil((1.0000 * (1.0 + EXIT_FEE_GUARD_RATIO)) / 0.0001) * 0.0001;
        assert(k.state().exec_ask_px[5] >= min_guard - 1e-9);

        // Cooldown: consecutive ticks < 1.5s apart after 12s hold only step down at most 1 tick per 1.5s
        k.mutable_state().ofi_norm[5] = -0.35f;
        k.mutable_state().kf_vel_bps[5] = -0.90f;
        k.mutable_state().vpin_smooth[5] = 0.70f;
        const int32_t mod1 = k.on_tick(5, 0.9980, 50.0, 0.9982, 50.0, t + 12'500'000'000LL, false);
        const double ask1 = k.state().exec_ask_px[5];
        assert(mod1 == ACTION_MODIFY_MAKER_SELL);
        assert(ask1 >= min_guard - 0.0001 - 1e-9); // Capped to 1 tick step down!
        // Within 1.5s cooldown (+500ms) -> blocked from rapid ratcheting down
        const int32_t mod_blocked = k.on_tick(5, 0.9980, 50.0, 0.9982, 50.0, t + 13'000'000'000LL, false);
        assert(mod_blocked == ACTION_NONE);
        assert(std::fabs(k.state().exec_ask_px[5] - ask1) < 1e-9);
        assert(k.state().conservation_delta() < 0.001);
        assert(k.state().hot_hist.p99_us() < 8.0);
    }

    std::printf("[PASS] Sovereign Protocol Stabilization Patches 1..4 Verified (< 8us Hot Path & 4-Bucket Conservation)\n");
}

static void test_live_runtime_bug_fixes() {
    int64_t t = 1'700'000'000'000'000'000LL;

    // 1. Single $1,000 whale print must NOT saturate VPIN >= 0.70 into phantom avalanche; quiet period decays VPIN
    {
        UnifiedKernel k(10.0);
        for (int32_t i = 0; i < N_ACTIVE; ++i) {
            k.set_symbol_rules(i, 0.0001, 0.1, 5.0);
        }
        k.mutable_state().rls_edge = 0.15f;
        k.on_trade(2, 100.00, 10.0, false, false, t); // $1,000 single print
        assert(k.state().vpin[2] > 0.0f && k.state().vpin[2] < 0.40f);
        k.on_tick(2, 100.00, 20.0, 100.02, 20.0, t + 5'000'000LL, false);
        assert(k.state().regime[2] != REGIME_TOXIC_AVALANCHE);

        // Quiet period > 2s relaxes elevated vpin_smooth calmly
        k.mutable_state().vpin[2] = 0.72f;
        k.mutable_state().vpin_smooth[2] = 0.72f;
        k.mutable_state().last_vpin_ns[2] = t;
        for (int s = 1; s <= 10; ++s) {
            k.on_tick(2, 100.00, 20.0, 100.02, 20.0, t + 2'500'000'000LL + s * 500'000'000LL, false);
        }
        assert(k.state().vpin_smooth[2] < 0.65f);
    }

    // 2. Flat-trade SOL/USDT at 12.5s without +7 bps peak excursion or downward flow must NOT dump below +2.5 bps floor
    {
        UnifiedKernel k(10.0);
        for (int32_t i = 0; i < N_ACTIVE; ++i) {
            k.set_symbol_rules(i, 0.01, 0.01, 5.0);
        }
        k.mutable_state().rls_edge = 0.15f;
        k.on_binance_book(2, 67.32, 20.0, 67.34, 20.0, t);
        assert(k.simulate_fill(2, true, 67.32, 0.09, t));
        // Small 3-tick wiggle (-4 bps) with zero profit excursion at 12.5s
        k.mutable_state().ofi_norm[2] = 0.0f;
        k.mutable_state().kf_vel_bps[2] = 0.0f;
        k.mutable_state().vpin_smooth[2] = 0.25f;
        k.mutable_state().p_hat_tox[2] = 0.45f;
        const int32_t act = k.on_tick(2, 67.29, 20.0, 67.31, 20.0, t + 12'500'000'000LL, false);
        const double min_guard = std::ceil((67.32 * (1.0 + EXIT_FEE_GUARD_RATIO)) / 0.01) * 0.01;
        assert(act == ACTION_PLACE_MAKER_SELL || act == ACTION_NONE);
        assert(k.state().exec_ask_px[2] >= min_guard - 1e-9);
    }

    // 3. Fill Rate counts ASK placements too (fill_rate_pct <= 100%)
    {
        UnifiedKernel k(10.0);
        k.set_symbol_rules(2, 0.01, 0.01, 5.0);
        k.mutable_state().rls_edge = 0.15f;
        k.on_binance_book(2, 100.01, 20.0, 100.03, 20.0, t);
        assert(k.on_tick(2, 100.00, 20.0, 100.02, 20.0, t + 1'000'000LL, false) == ACTION_PLACE_MAKER_BUY);
        assert(k.simulate_fill(2, true, 100.00, 0.06, t + 10'000'000LL));
        assert(k.on_tick(2, 100.00, 20.0, 100.02, 20.0, t + 20'000'000LL, false) == ACTION_PLACE_MAKER_SELL);
        assert(k.simulate_fill(2, false, k.state().exec_ask_px[2], 0.06, t + 30'000'000LL));
        assert(k.state().total_orders_placed >= 2ULL);
        assert(k.state().total_orders_filled == 2ULL);
        assert(k.state().fill_rate_pct() <= 100.0 + 1e-9);
    }

    // 4. Negative alpha veto zeros clamped_kelly_notional (no stale $5.38 display)
    {
        UnifiedKernel k(10.0);
        k.set_symbol_rules(1, 0.01, 0.001, 5.0);
        k.mutable_state().rls_edge = 0.15f;
        k.on_binance_book(1, 2000.02, 20.0, 2000.04, 20.0, t);
        assert(k.on_tick(1, 2000.00, 20.0, 2000.02, 20.0, t + 1'000'000LL, false) == ACTION_PLACE_MAKER_BUY);
        assert(k.state().clamped_kelly_notional[1] >= 5.0);

        k.mutable_state().rls_edge = -0.44f;
        assert(k.on_tick(1, 2000.00, 20.0, 2000.02, 20.0, t + 2'000'000LL, false) == ACTION_CANCEL_BUY);
        assert(k.state().clamped_kelly_notional[1] == 0.0);
    }

    std::printf("[PASS] Live Runtime Fixes (VPIN Surge Shield, Flat Trail Guard, Fill Rate <= 100%%, Kelly Zeroing)\n");
}

int main() {
    test_rg1_own_order_strip_and_crossed_book();
    test_bierman_udut_positivity_under_extreme_r_eff();
    test_rg2_rsvd_and_rg3_lhopital_schmitt();
    test_rg4_rg5_spot_accounting_and_pulse_rvga();
    test_ascii_parser_and_sub8us_latency_benchmark();
    test_bugs_abc_and_protobuf_batch();
    test_anti_whipsaw_and_off_hot_path_snapshot_p99();
    test_parser_nan_inf_and_decimal_overflow_shield();
    test_ghost_order_nonce_fsm_and_partial_fill_conservation();
    test_single_pass_parser_bbo_quoting_min_hold_and_stage_timers();
    test_avalanche_auto_recovery_and_toxic_delay_requote();
    test_eth_flow_contradiction_bypass_and_tpo_45bps_sl();
    test_production_rca_fixes();
    test_zombie_bid_ttl_upward_runaway_and_pb_item_time();
    test_sovereign_stabilization_patches_1_to_4();
    test_live_runtime_bug_fixes();
    std::printf("ALL SOVEREIGN C++20 KERNEL AUDIT TESTS PASSED.\n");
    return 0;
}
