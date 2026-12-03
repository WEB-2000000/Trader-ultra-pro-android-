#pragma once

#include "kernel_types.hpp"

namespace sovereign {

struct KernelConfig {
    // Stage 0 (RG-1)
    float k_cap = 4.0f;
    float tau_spoof_s = 0.25f;

    // Stage 1 (Bierman UDU^T + Huber-Mahalanobis)
    float q_acc_base = 12.0f;
    float z_hub = 2.0f;
    float z_max = 4.5f;
    float eta_spoof = 0.85f;
    float z_bn_shock = 3.0f;

    // Stage 2 (RG-2 Anti-TOXIN RSVD)
    float q_mag = 0.125f;

    // Stage 3 (Hawkes + VPIN + RG-3 Schmitt)
    float alpha_mx = 0.45f;
    float beta_mx = 1.60f;
    float alpha_bn = 0.55f;
    float beta_bn = 2.00f;
    float mu0 = 0.12f;
    float sigma_tick_bps = 1.25f;
    float zeta_ofi = 0.45f;
    float tau_cxl_s = 0.08f;
    float tau_snap_s = 0.25f;
    float delta_l_s = 0.04f;
    float omega_h = 0.60f;
    float sig_min_floor = 0.08f;
    float ew_alpha = 0.04f;
    float theta_warn = 2.25f;
    float theta_crit = 3.25f;
    float delta_hys_k = 0.25f;
    float pi_thresh = 0.35f;

    // Stage 5 (RG-4 Spot A-S & OU-PULSE)
    float gamma_0 = 0.08f;
    float eta_h = 0.35f;
    float sig_rel_bps = 2.20f;
    float bar_imp_bps = 3.20f;
    float bar_markout_bps = 3.80f;
    float kappa_tox = 0.90f;
    float base_as_bps = 0.55f;
    float vpin_slope_bps = 2.00f;
    float c_as = 0.45f;
    float beta_exploit = 0.85f;
    float sig_p_bps = 1.10f;
    float delta_max_bps = 6.50f;
    float tau_ttl_s = 3.50f;
    float p_cut = 0.72f;
};

class UnifiedKernel {
public:
    explicit UnifiedKernel(double initial_capital_usdt = 10.0) noexcept;
    ~UnifiedKernel() = default;

    UnifiedKernel(const UnifiedKernel&) = delete;
    UnifiedKernel& operator=(const UnifiedKernel&) = delete;

    void reset(double initial_capital_usdt = 10.0) noexcept;
    void set_engine_flags(bool halted, bool paper_trading, bool force_trade, bool warmup_active) noexcept;
    void reset_circuit_breaker() noexcept;
    void set_symbol_rules(int32_t sym, double tick_size, double step_size, double min_notional) noexcept;
    void set_own_order(int32_t sym, double bid_px, double bid_qty, double ask_px, double ask_qty) noexcept;

    // Single-writer hot-path entry points (ZERO heap allocations)
    void on_binance_book(int32_t sym, double bid_px, double bid_qty, double ask_px, double ask_qty, int64_t now_ns) noexcept;
    int32_t on_tick(int32_t sym, double raw_bid_px, double raw_bid_qty, double raw_ask_px, double raw_ask_qty, int64_t now_ns, bool allow_inline_snapshot = true) noexcept;
    void on_trade(int32_t sym, double price, double qty, bool is_buy_aggressor, bool is_binance, int64_t now_ns, int64_t event_ts_ms = 0) noexcept;

    // Paper/Live reconciliation & 4-bucket accounting
    void sync_account_balances(double free_usdt, double locked_usdt) noexcept;
    bool reconcile_position_ssot(double free_usdt, double locked_usdt, int32_t sym, double inv_qty, double inv_cost_usdt, int64_t now_ns) noexcept;
    void on_external_order_cancel(int32_t sym) noexcept;
    bool simulate_fill(int32_t sym, bool is_buy, double fill_px, double fill_qty, int64_t now_ns) noexcept;
    bool reconcile_order_state(
        int32_t sym,
        bool is_buy,
        uint64_t nonce,
        int32_t new_state,
        double order_px,
        double filled_qty,
        double total_qty,
        int64_t now_ns
    ) noexcept;
    void trigger_emergency_circuit_breaker(int64_t now_ns) noexcept;

    // Direct test & verification helpers
    void run_snapshot_slice(int64_t now_ns) noexcept;
    void check_circuit_breaker_fast(int64_t now_ns) noexcept;
    void force_r_eff_test_step(int32_t sym, float y_mx_bps, float dt_s, float r_eff_override) noexcept;

    const KernelState& state() const noexcept { return state_; }
    KernelState& mutable_state() noexcept { return state_; }
    const KernelConfig& config() const noexcept { return cfg_; }

private:
    alignas(64) KernelState state_{};
    KernelConfig cfg_{};

    void stage0_rg1_prefilter(int32_t sym, double raw_bid_px, double raw_bid_qty, double raw_ask_px, double raw_ask_qty, int64_t now_ns) noexcept;
    void stage1_bierman_kalman(int32_t sym, float dt_s, float y_mx_bps, float y_bn_bps, bool has_bn, bool bn_shock, float r_eff_override = -1.0f) noexcept;
    void stage2_hot_graph_coherence(int32_t sym) noexcept;
    void stage2_snapshot_rsvd() noexcept;
    void stage3_hawkes_vpin_schmitt(int32_t sym, int64_t now_ns) noexcept;
    void stage4_pulse_forward(int32_t sym) noexcept;
    void stage4_pulse_mature_labels(int64_t now_ns) noexcept;
    int32_t stage5_rg4_spot_quote_and_exit(int32_t sym, int64_t now_ns) noexcept;

    void update_ou_persistence(int32_t sym) noexcept;
    static void jacobi_sym_8x8(float a[RSVD_K][RSVD_K], float v[RSVD_K][RSVD_K], float evals[RSVD_K]) noexcept;
};

} // namespace sovereign
