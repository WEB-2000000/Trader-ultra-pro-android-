#include <jni.h>
#include <cstdint>
#include <cstring>
#include <ctime>
#include <new>

#include "unified_kernel.hpp"
#include "ascii_feed_parser.hpp"

using sovereign::AsciiFeedParser;
using sovereign::KernelState;
using sovereign::N_ACTIVE;
using sovereign::ParsedFrame;
using sovereign::UnifiedKernel;

namespace {

inline uint64_t jni_now_ns() noexcept {
    struct timespec ts {};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint64_t>(ts.tv_sec) * 1'000'000'000ULL +
           static_cast<uint64_t>(ts.tv_nsec);
}

constexpr int32_t HOT_OFFSET_LONGS = 0;          // 12 x int64_t (0..95)
constexpr int32_t HOT_OFFSET_DOUBLES = 96;       // 10 x double  (96..175)
constexpr int32_t HOT_OFFSET_DEAL_PX = 176;      // 16 x double  (176..303)
constexpr int32_t HOT_OFFSET_DEAL_QTY = 304;     // 16 x double  (304..431)
constexpr int32_t HOT_OFFSET_DEAL_BUY = 432;     // 16 x int32_t (432..495)
constexpr int32_t HOT_OFFSET_STAGE_NS = 512;     // 5 x int64_t  (512..551)
constexpr int32_t HOT_OFFSET_EXEC_METRICS = 560; // 3 x double   (560..583)
constexpr int32_t HOT_OFFSET_EXTRA_STAGE_NS = 584; // 4 x int64_t (584..615)
constexpr int32_t HOT_MIN_BYTES = 616;
constexpr int32_t HOT_OFFSET_CTRL_IN = 768;      // 4 x int32 + 2 x float + uint32 seq + float rls_edge + int32 brain_trending + int32 brain_toxic_halt (768..807)
constexpr int32_t HOT_CTRL_MIN_BYTES = 808;

constexpr int32_t SNAP_OFFSET_SCALAR_D = 0;    // 16 x double  (0..127)
constexpr int32_t SNAP_OFFSET_SCALAR_L = 128;  // 12 x int64_t (128..223)
constexpr int32_t SNAP_OFFSET_SYM_D = 224;     // N_ACTIVE * 30 x double (224..2623)
constexpr int32_t SNAP_OFFSET_SYM_I = 2624;    // N_ACTIVE * 10 x int32_t (2624..3023)
constexpr int32_t SNAP_OFFSET_SYM_L = 3024;    // N_ACTIVE * 4 x int64_t (3024..3343)
constexpr int32_t SNAP_OFFSET_EVAL_LEAD = 3344; // N_ACTIVE * 2 x double (3344..3503)
constexpr int32_t SNAP_MIN_BYTES = 3504;

struct KernelHandle {
    UnifiedKernel kernel;
    uint8_t* hot_ptr = nullptr;
    int32_t hot_cap = 0;
    uint8_t* snap_ptr = nullptr;
    int32_t snap_cap = 0;
    uint32_t last_ctrl_seq = 0U;

    explicit KernelHandle(double initial_capital_usdt) noexcept
        : kernel(initial_capital_usdt) {}
};

inline void apply_hot_ctrl_in(KernelHandle* h) noexcept {
    if (h == nullptr || h->hot_ptr == nullptr || h->hot_cap < HOT_CTRL_MIN_BYTES) return;
    uint32_t seq = 0U;
    std::memcpy(&seq, h->hot_ptr + HOT_OFFSET_CTRL_IN + 24, sizeof(seq));
    if (seq == 0U || seq == h->last_ctrl_seq) return;
    h->last_ctrl_seq = seq;

    int32_t flags[4]{};
    float fvals[2]{};
    float rls_edge = 0.0f;
    int32_t brain_trending = 0;
    int32_t brain_toxic_halt = 0;
    std::memcpy(flags, h->hot_ptr + HOT_OFFSET_CTRL_IN, sizeof(flags));
    std::memcpy(fvals, h->hot_ptr + HOT_OFFSET_CTRL_IN + 16, sizeof(fvals));
    std::memcpy(&rls_edge, h->hot_ptr + HOT_OFFSET_CTRL_IN + 28, sizeof(rls_edge));
    std::memcpy(&brain_trending, h->hot_ptr + HOT_OFFSET_CTRL_IN + 32, sizeof(brain_trending));
    std::memcpy(&brain_toxic_halt, h->hot_ptr + HOT_OFFSET_CTRL_IN + 36, sizeof(brain_toxic_halt));

    h->kernel.set_engine_flags(flags[0] != 0, flags[1] != 0, flags[2] != 0, flags[3] != 0);
    float jitter_ms = fvals[0];
    if (!std::isfinite(jitter_ms) || jitter_ms < 0.0f) jitter_ms = 0.0f;
    if (jitter_ms > 500.0f) jitter_ms = 500.0f;
    h->kernel.mutable_state().feed_jitter_s = jitter_ms * 1e-3f;
    h->kernel.mutable_state().rls_edge = std::isfinite(rls_edge) ? rls_edge : 0.0f;
    h->kernel.mutable_state().brain_trending = (brain_trending != 0) ? 1 : 0;
    h->kernel.mutable_state().brain_toxic_halt = (brain_toxic_halt != 0) ? 1 : 0;
}

inline KernelHandle* handle_struct(jlong handle) noexcept {
    return reinterpret_cast<KernelHandle*>(static_cast<uintptr_t>(handle));
}

inline UnifiedKernel* from_handle(jlong handle) noexcept {
    KernelHandle* h = handle_struct(handle);
    return (h != nullptr) ? &h->kernel : nullptr;
}

inline void write_hot_shared(
    KernelHandle* h,
    int32_t msg_type,
    int32_t sym,
    int32_t action,
    const ParsedFrame& frame
) noexcept {
    if (h == nullptr || h->hot_ptr == nullptr || h->hot_cap < HOT_MIN_BYTES) return;
    const KernelState& st = h->kernel.state();
    const bool valid_sym = (sym >= 0 && sym < N_ACTIVE);

    int64_t lbuf[12] = {
        static_cast<int64_t>(msg_type),
        static_cast<int64_t>(sym),
        static_cast<int64_t>(action),
        valid_sym ? static_cast<int64_t>(st.reject_code[sym]) : 0LL,
        valid_sym ? static_cast<int64_t>(st.crossed_book[sym]) : 0LL,
        static_cast<int64_t>(frame.event_ts_ms),
        frame.is_buy_aggressor ? 1LL : 0LL,
        static_cast<int64_t>(frame.deal_count),
        valid_sym ? static_cast<int64_t>(st.bid_order_nonce[sym]) : 0LL,
        valid_sym ? static_cast<int64_t>(st.ask_order_nonce[sym]) : 0LL,
        valid_sym ? static_cast<int64_t>(st.bid_order_state[sym]) : 0LL,
        valid_sym ? static_cast<int64_t>(st.ask_order_state[sym]) : 0LL,
    };
    std::memcpy(h->hot_ptr + HOT_OFFSET_LONGS, lbuf, sizeof(lbuf));

    double exec_px = 0.0;
    if (valid_sym) {
        exec_px = (action == sovereign::ACTION_PLACE_MAKER_SELL ||
                   action == sovereign::ACTION_MODIFY_MAKER_SELL ||
                   action == sovereign::ACTION_COLLAR_IOC_EXIT)
            ? st.exec_ask_px[sym]
            : st.exec_bid_px[sym];
    }
    double dbuf[10] = {
        exec_px,
        valid_sym ? st.exec_qty[sym] : 0.0,
        frame.bid_px,
        frame.ask_px,
        frame.bid_qty,
        frame.ask_qty,
        frame.trade_px,
        frame.trade_qty,
        valid_sym ? st.active_bid_px[sym] : 0.0,
        valid_sym ? st.active_ask_px[sym] : 0.0,
    };
    std::memcpy(h->hot_ptr + HOT_OFFSET_DOUBLES, dbuf, sizeof(dbuf));

    if (msg_type == sovereign::MSG_MEXC_DEAL && frame.deal_count > 1) {
        const int32_t n_deals = (frame.deal_count <= sovereign::CPP_MAX_DEALS_BATCH)
            ? frame.deal_count
            : sovereign::CPP_MAX_DEALS_BATCH;
        int32_t buy_buf[sovereign::CPP_MAX_DEALS_BATCH]{};
        for (int32_t d = 0; d < n_deals; ++d) {
            buy_buf[d] = (frame.deal_is_buy[d] != 0U) ? 1 : 0;
        }
        std::memcpy(h->hot_ptr + HOT_OFFSET_DEAL_PX, frame.deal_px, static_cast<size_t>(n_deals) * sizeof(double));
        std::memcpy(h->hot_ptr + HOT_OFFSET_DEAL_QTY, frame.deal_qty, static_cast<size_t>(n_deals) * sizeof(double));
        std::memcpy(h->hot_ptr + HOT_OFFSET_DEAL_BUY, buy_buf, static_cast<size_t>(n_deals) * sizeof(int32_t));
    }

    const int64_t stage_ns[5] = {
        static_cast<int64_t>(st.last_parse_ns),
        static_cast<int64_t>(st.last_micro_ns),
        static_cast<int64_t>(st.last_graph_ns),
        static_cast<int64_t>(st.last_risk_ns),
        static_cast<int64_t>(st.last_exec_ns),
    };
    std::memcpy(h->hot_ptr + HOT_OFFSET_STAGE_NS, stage_ns, sizeof(stage_ns));

    const double exec_m[3] = {
        valid_sym ? static_cast<double>(st.lead_delta_bps[sym]) : 0.0,
        valid_sym ? static_cast<double>(st.ofi_norm[sym]) : 0.0,
        valid_sym ? static_cast<double>(st.p_hat_tox[sym]) : 0.0,
    };
    std::memcpy(h->hot_ptr + HOT_OFFSET_EXEC_METRICS, exec_m, sizeof(exec_m));

    const int64_t extra_ns[4] = {
        static_cast<int64_t>(st.last_continuum_ns),
        static_cast<int64_t>(st.last_kelly_ns),
        static_cast<int64_t>(st.last_exit_stage_ns),
        static_cast<int64_t>(st.last_hot_total_ns),
    };
    std::memcpy(h->hot_ptr + HOT_OFFSET_EXTRA_STAGE_NS, extra_ns, sizeof(extra_ns));
}

inline void write_snapshot_shared(KernelHandle* h) noexcept {
    if (h == nullptr || h->snap_ptr == nullptr || h->snap_cap < SNAP_MIN_BYTES) return;
    const KernelState& st = h->kernel.state();

    double sbuf[16] = {
        st.equity_usdt(),
        st.free_usdt,
        st.locked_usdt,
        st.asset_value_usdt(),
        st.realized_pnl_usdt,
        st.unrealized_pnl_usdt(),
        st.conservation_delta(),
        st.hot_hist.mean_us(),
        st.hot_hist.p99_us(),
        static_cast<double>(st.last_snap_us),
        static_cast<double>(st.hot_hist.max_ns) * 1e-3,
        static_cast<double>(st.h_flow_global),
        st.fill_rate_pct(),
        st.cancel_to_fill_ratio(),
        st.adverse_cancel_rate_pct(),
        static_cast<double>(st.engine_halted),
    };
    std::memcpy(h->snap_ptr + SNAP_OFFSET_SCALAR_D, sbuf, sizeof(sbuf));

    int64_t lbuf[12] = {
        static_cast<int64_t>(st.hot_hist.percentile_ns(0.99)),
        static_cast<int64_t>(st.total_ticks),
        static_cast<int64_t>(st.total_orders_placed),
        static_cast<int64_t>(st.total_orders_filled),
        static_cast<int64_t>(st.total_adverse_cancels),
        static_cast<int64_t>(st.r_vga_updates),
        static_cast<int64_t>(st.max_slots),
        static_cast<int64_t>(st.circuit_breaker_triggered),
        static_cast<int64_t>(st.ring.event_count),
        static_cast<int64_t>(st.epoch_count),
        static_cast<int64_t>(st.crossed_shield_count),
        static_cast<int64_t>(st.total_stale_cancels),
    };
    std::memcpy(h->snap_ptr + SNAP_OFFSET_SCALAR_L, lbuf, sizeof(lbuf));

    uint8_t* dst_d = h->snap_ptr + SNAP_OFFSET_SYM_D;
    uint8_t* dst_i = h->snap_ptr + SNAP_OFFSET_SYM_I;
    uint8_t* dst_l = h->snap_ptr + SNAP_OFFSET_SYM_L;
    for (int32_t i = 0; i < N_ACTIVE; ++i) {
        const double row_d[30] = {
            static_cast<double>(st.kf_x_bps[i]),
            static_cast<double>(st.p_whale[i]),
            static_cast<double>(st.vpin[i]),
            static_cast<double>(st.p_hat_tox[i]),
            static_cast<double>(st.c_graph[i]),
            static_cast<double>(st.s_t[i]),
            static_cast<double>(st.t_exit_s[i]),
            st.exec_bid_px[i],
            st.exec_ask_px[i],
            st.inv_qty[i],
            st.best_bid[i],
            st.best_ask[i],
            st.micro_mx_px[i],
            st.micro_bn_px[i],
            static_cast<double>(st.spread_bps[i]),
            static_cast<double>(st.ofi_norm[i]),
            static_cast<double>(st.kf_vel_bps[i]),
            static_cast<double>(st.lead_delta_bps[i]),
            static_cast<double>(st.basis_ema_bps[i]),
            st.anchor_price[i],
            static_cast<double>(st.dynamic_min_spread_bps[i]),
            static_cast<double>(st.effective_lead_floor_bps[i]),
            st.clamped_kelly_notional[i],
            static_cast<double>(st.phi_ou[i]),
            st.active_bid_px[i],
            st.active_ask_px[i],
            st.bid_order_qty[i],
            st.bid_order_filled[i],
            st.ask_order_qty[i],
            st.ask_order_filled[i],
        };
        std::memcpy(dst_d + static_cast<size_t>(i) * sizeof(row_d), row_d, sizeof(row_d));

        const int32_t row_i[10] = {
            st.regime[i],
            st.last_action[i],
            st.resync_required[i],
            st.trending_defense[i],
            st.book_valid[i],
            st.lead_valid[i],
            st.crossed_book[i],
            st.reject_code[i],
            st.bid_order_state[i],
            st.ask_order_state[i],
        };
        std::memcpy(dst_i + static_cast<size_t>(i) * sizeof(row_i), row_i, sizeof(row_i));

        const int64_t row_l[4] = {
            static_cast<int64_t>(st.bid_order_nonce[i]),
            static_cast<int64_t>(st.ask_order_nonce[i]),
            static_cast<int64_t>(st.bid_state_tick_id[i]),
            static_cast<int64_t>(st.ask_state_tick_id[i]),
        };
        std::memcpy(dst_l + static_cast<size_t>(i) * sizeof(row_l), row_l, sizeof(row_l));
    }

    double eval_d[N_ACTIVE * 2]{};
    for (int32_t i = 0; i < N_ACTIVE; ++i) {
        eval_d[i] = static_cast<double>(st.last_eval_lead_delta_bps[i]);
        eval_d[N_ACTIVE + i] = static_cast<double>(st.last_eval_lead_floor_bps[i]);
    }
    std::memcpy(h->snap_ptr + SNAP_OFFSET_EVAL_LEAD, eval_d, sizeof(eval_d));
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeCreateKernel(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jdouble initialCapitalUsdt
) {
    KernelHandle* h = new (std::nothrow) KernelHandle(initialCapitalUsdt);
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(h));
}

JNIEXPORT void JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeDestroyKernel(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    KernelHandle* h = handle_struct(handle);
    if (h != nullptr) {
        h->hot_ptr = nullptr;
        h->snap_ptr = nullptr;
        delete h;
    }
}

JNIEXPORT jboolean JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeBindSharedBuffers(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jobject hotActionBuf,
    jobject snapshotBuf
) {
    KernelHandle* h = handle_struct(handle);
    if (h == nullptr || hotActionBuf == nullptr || snapshotBuf == nullptr) return JNI_FALSE;
    void* hp = env->GetDirectBufferAddress(hotActionBuf);
    jlong hcap = env->GetDirectBufferCapacity(hotActionBuf);
    void* sp = env->GetDirectBufferAddress(snapshotBuf);
    jlong scap = env->GetDirectBufferCapacity(snapshotBuf);
    if (hp == nullptr || sp == nullptr || hcap < HOT_MIN_BYTES || scap < SNAP_MIN_BYTES) {
        return JNI_FALSE;
    }
    h->hot_ptr = static_cast<uint8_t*>(hp);
    h->hot_cap = static_cast<int32_t>(hcap);
    h->snap_ptr = static_cast<uint8_t*>(sp);
    h->snap_cap = static_cast<int32_t>(scap);
    write_snapshot_shared(h);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeResetPaper(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jdouble initialCapitalUsdt
) {
    UnifiedKernel* kernel = from_handle(handle);
    if (kernel != nullptr) {
        kernel->reset(initialCapitalUsdt);
    }
}

JNIEXPORT void JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeSetSymbolRules(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint symIdx,
    jdouble tickSize,
    jdouble stepSize,
    jdouble minNotional
) {
    UnifiedKernel* kernel = from_handle(handle);
    if (kernel != nullptr) {
        kernel->set_symbol_rules(symIdx, tickSize, stepSize, minNotional);
    }
}

JNIEXPORT void JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeSetOwnOrder(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint symIdx,
    jdouble bidPx,
    jdouble bidQty,
    jdouble askPx,
    jdouble askQty
) {
    UnifiedKernel* kernel = from_handle(handle);
    if (kernel != nullptr) {
        kernel->set_own_order(symIdx, bidPx, bidQty, askPx, askQty);
    }
}

JNIEXPORT void JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeSetEngineFlags(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jboolean halted,
    jboolean paperTrading,
    jboolean forceTrade,
    jboolean warmupActive
) {
    UnifiedKernel* kernel = from_handle(handle);
    if (kernel != nullptr) {
        kernel->set_engine_flags(
            halted == JNI_TRUE,
            paperTrading == JNI_TRUE,
            forceTrade == JNI_TRUE,
            warmupActive == JNI_TRUE
        );
    }
}

JNIEXPORT void JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeResetCircuitBreaker(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    UnifiedKernel* kernel = from_handle(handle);
    if (kernel != nullptr) {
        kernel->reset_circuit_breaker();
    }
}

JNIEXPORT jint JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeProcessDirectBuffer(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jobject directBuf,
    jint length,
    jlong nowNs
) {
    UnifiedKernel* kernel = from_handle(handle);
    if (kernel == nullptr || directBuf == nullptr || length <= 0) return 0;

    const void* raw = env->GetDirectBufferAddress(directBuf);
    if (raw == nullptr) return 0;

    ParsedFrame frame{};
    const uint64_t tp0 = jni_now_ns();
    const bool parsed = AsciiFeedParser::scan(static_cast<const uint8_t*>(raw), length, frame);
    const uint64_t tp1 = jni_now_ns();
    KernelState& mst = kernel->mutable_state();
    mst.last_parse_ns = (tp1 >= tp0) ? (tp1 - tp0) : 0ULL;
    if (!parsed) {
        mst.last_hot_total_ns = mst.last_parse_ns;
        return 0;
    }

    switch (frame.type) {
        case sovereign::MSG_BINANCE_BOOK_TICKER:
            kernel->on_binance_book(frame.sym, frame.bid_px, frame.bid_qty, frame.ask_px, frame.ask_qty, nowNs);
            return 0;
        case sovereign::MSG_BINANCE_AGG_TRADE:
            kernel->on_trade(frame.sym, frame.trade_px, frame.trade_qty, frame.is_buy_aggressor, true, nowNs, frame.event_ts_ms);
            return 0;
        case sovereign::MSG_MEXC_BOOK_TICKER:
            return kernel->on_tick(frame.sym, frame.bid_px, frame.bid_qty, frame.ask_px, frame.ask_qty, nowNs, false);
        case sovereign::MSG_MEXC_DEAL:
            if (frame.deal_count <= 1) {
                kernel->on_trade(frame.sym, frame.trade_px, frame.trade_qty, frame.is_buy_aggressor, false, nowNs, frame.event_ts_ms);
            } else {
                for (int32_t d = 0; d < frame.deal_count; ++d) {
                    kernel->on_trade(frame.sym, frame.deal_px[d], frame.deal_qty[d], frame.deal_is_buy[d] != 0U, false, nowNs, frame.event_ts_ms);
                }
            }
            return 0;
        default:
            return 0;
    }
}

JNIEXPORT jint JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeProcessDirectFrame(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jobject directBuf,
    jint length,
    jlong nowNs,
    jlongArray longOut,
    jdoubleArray doubleOut,
    jdoubleArray dealPxOut,
    jdoubleArray dealQtyOut,
    jintArray dealBuyOut
) {
    UnifiedKernel* kernel = from_handle(handle);
    if (kernel == nullptr || directBuf == nullptr || length <= 0) return 0;

    const void* raw = env->GetDirectBufferAddress(directBuf);
    if (raw == nullptr) return 0;

    ParsedFrame frame{};
    const uint64_t tp0 = jni_now_ns();
    const bool parsed = AsciiFeedParser::scan(static_cast<const uint8_t*>(raw), length, frame);
    const uint64_t tp1 = jni_now_ns();
    KernelState& mst = kernel->mutable_state();
    mst.last_parse_ns = (tp1 >= tp0) ? (tp1 - tp0) : 0ULL;
    if (!parsed) {
        mst.last_hot_total_ns = mst.last_parse_ns;
        if (longOut != nullptr && env->GetArrayLength(longOut) >= 8) {
            jlong zero[8]{};
            zero[1] = -1;
            env->SetLongArrayRegion(longOut, 0, 8, zero);
        }
        return 0;
    }

    int32_t action = sovereign::ACTION_NONE;
    switch (frame.type) {
        case sovereign::MSG_BINANCE_BOOK_TICKER:
            kernel->on_binance_book(frame.sym, frame.bid_px, frame.bid_qty, frame.ask_px, frame.ask_qty, nowNs);
            break;
        case sovereign::MSG_BINANCE_AGG_TRADE:
            kernel->on_trade(frame.sym, frame.trade_px, frame.trade_qty, frame.is_buy_aggressor, true, nowNs, frame.event_ts_ms);
            break;
        case sovereign::MSG_MEXC_BOOK_TICKER:
            action = kernel->on_tick(frame.sym, frame.bid_px, frame.bid_qty, frame.ask_px, frame.ask_qty, nowNs, false);
            break;
        case sovereign::MSG_MEXC_DEAL:
            if (frame.deal_count <= 1) {
                kernel->on_trade(frame.sym, frame.trade_px, frame.trade_qty, frame.is_buy_aggressor, false, nowNs, frame.event_ts_ms);
            } else {
                for (int32_t d = 0; d < frame.deal_count; ++d) {
                    kernel->on_trade(frame.sym, frame.deal_px[d], frame.deal_qty[d], frame.deal_is_buy[d] != 0U, false, nowNs, frame.event_ts_ms);
                }
            }
            break;
        default:
            break;
    }

    const KernelState& st = kernel->state();
    const int32_t sym = frame.sym;
    const bool validSym = (sym >= 0 && sym < N_ACTIVE);

    if (longOut != nullptr && env->GetArrayLength(longOut) >= 8) {
        jlong lbuf[8] = {
            static_cast<jlong>(frame.type),
            static_cast<jlong>(sym),
            static_cast<jlong>(action),
            validSym ? static_cast<jlong>(st.reject_code[sym]) : 0LL,
            validSym ? static_cast<jlong>(st.crossed_book[sym]) : 0LL,
            static_cast<jlong>(frame.event_ts_ms),
            frame.is_buy_aggressor ? 1LL : 0LL,
            static_cast<jlong>(frame.deal_count)
        };
        env->SetLongArrayRegion(longOut, 0, 8, lbuf);
    }

    if (doubleOut != nullptr && env->GetArrayLength(doubleOut) >= 8) {
        double execPx = 0.0;
        if (validSym) {
            execPx = (action == sovereign::ACTION_PLACE_MAKER_SELL ||
                      action == sovereign::ACTION_MODIFY_MAKER_SELL ||
                      action == sovereign::ACTION_COLLAR_IOC_EXIT)
                ? st.exec_ask_px[sym]
                : st.exec_bid_px[sym];
        }
        jdouble dbuf[8] = {
            execPx,
            validSym ? st.exec_qty[sym] : 0.0,
            frame.bid_px,
            frame.ask_px,
            frame.bid_qty,
            frame.ask_qty,
            frame.trade_px,
            frame.trade_qty
        };
        env->SetDoubleArrayRegion(doubleOut, 0, 8, dbuf);
    }

    if (frame.type == sovereign::MSG_MEXC_DEAL && frame.deal_count > 1 &&
        dealPxOut != nullptr && dealQtyOut != nullptr && dealBuyOut != nullptr) {
        const int32_t nDeals = frame.deal_count <= sovereign::CPP_MAX_DEALS_BATCH
            ? frame.deal_count
            : sovereign::CPP_MAX_DEALS_BATCH;
        if (env->GetArrayLength(dealPxOut) >= nDeals &&
            env->GetArrayLength(dealQtyOut) >= nDeals &&
            env->GetArrayLength(dealBuyOut) >= nDeals) {
            jint buyBuf[sovereign::CPP_MAX_DEALS_BATCH]{};
            for (int32_t d = 0; d < nDeals; ++d) {
                buyBuf[d] = (frame.deal_is_buy[d] != 0U) ? 1 : 0;
            }
            env->SetDoubleArrayRegion(dealPxOut, 0, nDeals, frame.deal_px);
            env->SetDoubleArrayRegion(dealQtyOut, 0, nDeals, frame.deal_qty);
            env->SetIntArrayRegion(dealBuyOut, 0, nDeals, buyBuf);
        }
    }

    return action;
}

JNIEXPORT jint JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeProcessDirectFrameZeroCopy(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jobject directBuf,
    jint length,
    jlong nowNs
) {
    KernelHandle* h = handle_struct(handle);
    if (h == nullptr || directBuf == nullptr || length <= 0) return 0;

    apply_hot_ctrl_in(h);

    const void* raw = env->GetDirectBufferAddress(directBuf);
    if (raw == nullptr) return 0;

    ParsedFrame frame{};
    const uint64_t tp0 = jni_now_ns();
    const bool parsed = AsciiFeedParser::scan(static_cast<const uint8_t*>(raw), length, frame);
    const uint64_t tp1 = jni_now_ns();
    KernelState& mst = h->kernel.mutable_state();
    mst.last_parse_ns = (tp1 >= tp0) ? (tp1 - tp0) : 0ULL;
    if (!parsed) {
        mst.last_hot_total_ns = mst.last_parse_ns;
        write_hot_shared(h, 0, -1, sovereign::ACTION_NONE, frame);
        return 0;
    }

    int32_t action = sovereign::ACTION_NONE;
    switch (frame.type) {
        case sovereign::MSG_BINANCE_BOOK_TICKER:
            h->kernel.on_binance_book(frame.sym, frame.bid_px, frame.bid_qty, frame.ask_px, frame.ask_qty, nowNs);
            break;
        case sovereign::MSG_BINANCE_AGG_TRADE:
            h->kernel.on_trade(frame.sym, frame.trade_px, frame.trade_qty, frame.is_buy_aggressor, true, nowNs, frame.event_ts_ms);
            break;
        case sovereign::MSG_MEXC_BOOK_TICKER:
            action = h->kernel.on_tick(frame.sym, frame.bid_px, frame.bid_qty, frame.ask_px, frame.ask_qty, nowNs, false);
            break;
        case sovereign::MSG_MEXC_DEAL:
            if (frame.deal_count <= 1) {
                h->kernel.on_trade(frame.sym, frame.trade_px, frame.trade_qty, frame.is_buy_aggressor, false, nowNs, frame.event_ts_ms);
            } else {
                for (int32_t d = 0; d < frame.deal_count; ++d) {
                    h->kernel.on_trade(frame.sym, frame.deal_px[d], frame.deal_qty[d], frame.deal_is_buy[d] != 0U, false, nowNs, frame.event_ts_ms);
                }
            }
            break;
        default:
            break;
    }

    write_hot_shared(h, frame.type, frame.sym, action, frame);
    return action;
}

JNIEXPORT jint JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeOnMexcBook(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint symIdx,
    jdouble bidPx,
    jdouble bidQty,
    jdouble askPx,
    jdouble askQty,
    jlong nowNs
) {
    UnifiedKernel* kernel = from_handle(handle);
    if (kernel == nullptr) return 0;
    return kernel->on_tick(symIdx, bidPx, bidQty, askPx, askQty, nowNs, false);
}

JNIEXPORT jint JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeOnMexcBookZeroCopy(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint symIdx,
    jdouble bidPx,
    jdouble bidQty,
    jdouble askPx,
    jdouble askQty,
    jlong nowNs
) {
    KernelHandle* h = handle_struct(handle);
    if (h == nullptr) return 0;
    apply_hot_ctrl_in(h);
    h->kernel.mutable_state().last_parse_ns = 0ULL;
    const int32_t action = h->kernel.on_tick(symIdx, bidPx, bidQty, askPx, askQty, nowNs, false);
    ParsedFrame synth{};
    synth.type = sovereign::MSG_MEXC_BOOK_TICKER;
    synth.sym = symIdx;
    synth.bid_px = bidPx;
    synth.bid_qty = bidQty;
    synth.ask_px = askPx;
    synth.ask_qty = askQty;
    write_hot_shared(h, sovereign::MSG_MEXC_BOOK_TICKER, symIdx, action, synth);
    return action;
}

JNIEXPORT void JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeRunSnapshotSlice(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jlong nowNs
) {
    UnifiedKernel* kernel = from_handle(handle);
    if (kernel != nullptr) {
        kernel->run_snapshot_slice(nowNs);
    }
}

JNIEXPORT void JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeRunSnapshotSliceZeroCopy(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jlong nowNs
) {
    KernelHandle* h = handle_struct(handle);
    if (h != nullptr) {
        h->kernel.run_snapshot_slice(nowNs);
        write_snapshot_shared(h);
    }
}

JNIEXPORT void JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeWriteSnapshotShared(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    KernelHandle* h = handle_struct(handle);
    if (h != nullptr) {
        write_snapshot_shared(h);
    }
}

JNIEXPORT jboolean JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeReconcileOrderState(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint symIdx,
    jboolean isBuy,
    jlong nonce,
    jint newState,
    jdouble orderPx,
    jdouble filledQty,
    jdouble totalQty,
    jlong nowNs
) {
    UnifiedKernel* kernel = from_handle(handle);
    if (kernel == nullptr) return JNI_FALSE;
    return kernel->reconcile_order_state(
        symIdx,
        isBuy == JNI_TRUE,
        static_cast<uint64_t>(nonce),
        newState,
        orderPx,
        filledQty,
        totalQty,
        nowNs
    ) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeOnBinanceBook(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint symIdx,
    jdouble bidPx,
    jdouble bidQty,
    jdouble askPx,
    jdouble askQty,
    jlong nowNs
) {
    UnifiedKernel* kernel = from_handle(handle);
    if (kernel != nullptr) {
        kernel->on_binance_book(symIdx, bidPx, bidQty, askPx, askQty, nowNs);
    }
}

JNIEXPORT void JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeOnTrade(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint symIdx,
    jdouble price,
    jdouble qty,
    jboolean isBuyAggressor,
    jboolean isBinance,
    jlong nowNs
) {
    UnifiedKernel* kernel = from_handle(handle);
    if (kernel != nullptr) {
        kernel->on_trade(symIdx, price, qty, isBuyAggressor == JNI_TRUE, isBinance == JNI_TRUE, nowNs);
    }
}

JNIEXPORT jboolean JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeSimulateFill(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint symIdx,
    jboolean isBuy,
    jdouble fillPx,
    jdouble fillQty,
    jlong nowNs
) {
    UnifiedKernel* kernel = from_handle(handle);
    if (kernel == nullptr) return JNI_FALSE;
    return kernel->simulate_fill(symIdx, isBuy == JNI_TRUE, fillPx, fillQty, nowNs) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeTriggerCircuitBreaker(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jlong nowNs
) {
    UnifiedKernel* kernel = from_handle(handle);
    if (kernel != nullptr) {
        kernel->trigger_emergency_circuit_breaker(nowNs);
    }
}

JNIEXPORT void JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeGetTelemetryInto(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jdoubleArray scalarOut,
    jlongArray longOut,
    jdoubleArray symDoubleOut,
    jintArray symIntOut
) {
    UnifiedKernel* kernel = from_handle(handle);
    if (kernel == nullptr) return;
    const KernelState& st = kernel->state();

    if (scalarOut != nullptr) {
        const jsize sLen = env->GetArrayLength(scalarOut);
        if (sLen >= 13) {
            jdouble buf[13] = {
                st.equity_usdt(),
                st.free_usdt,
                st.locked_usdt,
                st.asset_value_usdt(),
                st.realized_pnl_usdt,
                st.unrealized_pnl_usdt(),
                st.conservation_delta(),
                st.hot_hist.mean_us(),
                st.hot_hist.p99_us(),
                static_cast<double>(st.last_snap_us),
                st.fill_rate_pct(),
                st.cancel_to_fill_ratio(),
                st.adverse_cancel_rate_pct(),
            };
            env->SetDoubleArrayRegion(scalarOut, 0, 13, buf);
        } else if (sLen >= 10) {
            jdouble buf[10] = {
                st.equity_usdt(),
                st.free_usdt,
                st.locked_usdt,
                st.asset_value_usdt(),
                st.realized_pnl_usdt,
                st.unrealized_pnl_usdt(),
                st.conservation_delta(),
                st.hot_hist.mean_us(),
                st.hot_hist.p99_us(),
                static_cast<double>(st.last_snap_us),
            };
            env->SetDoubleArrayRegion(scalarOut, 0, 10, buf);
        }
    }

    if (longOut != nullptr && env->GetArrayLength(longOut) >= 10) {
        jlong lbuf[10] = {
            static_cast<jlong>(st.hot_hist.percentile_ns(0.99)),
            static_cast<jlong>(st.total_ticks),
            static_cast<jlong>(st.total_orders_placed),
            static_cast<jlong>(st.total_orders_filled),
            static_cast<jlong>(st.total_adverse_cancels),
            static_cast<jlong>(st.r_vga_updates),
            static_cast<jlong>(st.max_slots),
            static_cast<jlong>(st.circuit_breaker_triggered),
            static_cast<jlong>(st.ring.event_count),
            static_cast<jlong>(st.epoch_count),
        };
        env->SetLongArrayRegion(longOut, 0, 10, lbuf);
    }

    if (symDoubleOut != nullptr && env->GetArrayLength(symDoubleOut) >= N_ACTIVE * 10) {
        jdouble sbuf[N_ACTIVE * 10]{};
        for (int32_t i = 0; i < N_ACTIVE; ++i) {
            const int32_t base = i * 10;
            sbuf[base + 0] = static_cast<double>(st.kf_x_bps[i]);
            sbuf[base + 1] = static_cast<double>(st.p_whale[i]);
            sbuf[base + 2] = static_cast<double>(st.vpin[i]);
            sbuf[base + 3] = static_cast<double>(st.p_hat_tox[i]);
            sbuf[base + 4] = static_cast<double>(st.c_graph[i]);
            sbuf[base + 5] = static_cast<double>(st.s_t[i]);
            sbuf[base + 6] = static_cast<double>(st.t_exit_s[i]);
            sbuf[base + 7] = st.exec_bid_px[i];
            sbuf[base + 8] = st.exec_ask_px[i];
            sbuf[base + 9] = st.inv_qty[i];
        }
        env->SetDoubleArrayRegion(symDoubleOut, 0, N_ACTIVE * 10, sbuf);
    }

    if (symIntOut != nullptr && env->GetArrayLength(symIntOut) >= N_ACTIVE * 4) {
        jint ibuf[N_ACTIVE * 4]{};
        for (int32_t i = 0; i < N_ACTIVE; ++i) {
            const int32_t base = i * 4;
            ibuf[base + 0] = st.regime[i];
            ibuf[base + 1] = st.last_action[i];
            ibuf[base + 2] = st.resync_required[i];
            ibuf[base + 3] = st.trending_defense[i];
        }
        env->SetIntArrayRegion(symIntOut, 0, N_ACTIVE * 4, ibuf);
    }
}

JNIEXPORT void JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeGetFullTelemetryInto(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jdoubleArray scalarOut,
    jlongArray longOut,
    jdoubleArray symDoubleOut,
    jintArray symIntOut
) {
    UnifiedKernel* kernel = from_handle(handle);
    if (kernel == nullptr) return;
    const KernelState& st = kernel->state();

    if (scalarOut != nullptr) {
        const jsize sLen = env->GetArrayLength(scalarOut);
        if (sLen >= 16) {
            jdouble buf[16] = {
                st.equity_usdt(),
                st.free_usdt,
                st.locked_usdt,
                st.asset_value_usdt(),
                st.realized_pnl_usdt,
                st.unrealized_pnl_usdt(),
                st.conservation_delta(),
                st.hot_hist.mean_us(),
                st.hot_hist.p99_us(),
                static_cast<double>(st.last_snap_us),
                static_cast<double>(st.hot_hist.max_ns) * 1e-3,
                static_cast<double>(st.h_flow_global),
                st.fill_rate_pct(),
                st.cancel_to_fill_ratio(),
                st.adverse_cancel_rate_pct(),
                static_cast<double>(st.engine_halted),
            };
            env->SetDoubleArrayRegion(scalarOut, 0, 16, buf);
        } else if (sLen >= 12) {
            jdouble buf[12] = {
                st.equity_usdt(),
                st.free_usdt,
                st.locked_usdt,
                st.asset_value_usdt(),
                st.realized_pnl_usdt,
                st.unrealized_pnl_usdt(),
                st.conservation_delta(),
                st.hot_hist.mean_us(),
                st.hot_hist.p99_us(),
                static_cast<double>(st.last_snap_us),
                static_cast<double>(st.hot_hist.max_ns) * 1e-3,
                static_cast<double>(st.h_flow_global),
            };
            env->SetDoubleArrayRegion(scalarOut, 0, 12, buf);
        }
    }

    if (longOut != nullptr && env->GetArrayLength(longOut) >= 12) {
        jlong lbuf[12] = {
            static_cast<jlong>(st.hot_hist.percentile_ns(0.99)),
            static_cast<jlong>(st.total_ticks),
            static_cast<jlong>(st.total_orders_placed),
            static_cast<jlong>(st.total_orders_filled),
            static_cast<jlong>(st.total_adverse_cancels),
            static_cast<jlong>(st.r_vga_updates),
            static_cast<jlong>(st.max_slots),
            static_cast<jlong>(st.circuit_breaker_triggered),
            static_cast<jlong>(st.ring.event_count),
            static_cast<jlong>(st.epoch_count),
            static_cast<jlong>(st.crossed_shield_count),
            static_cast<jlong>(st.total_stale_cancels),
        };
        env->SetLongArrayRegion(longOut, 0, 12, lbuf);
    }

    if (symDoubleOut != nullptr) {
        const jsize sdLen = env->GetArrayLength(symDoubleOut);
        if (sdLen >= N_ACTIVE * 26) {
            jdouble sbuf[N_ACTIVE * 26]{};
            for (int32_t i = 0; i < N_ACTIVE; ++i) {
                const int32_t base = i * 26;
                sbuf[base + 0] = static_cast<double>(st.kf_x_bps[i]);
                sbuf[base + 1] = static_cast<double>(st.p_whale[i]);
                sbuf[base + 2] = static_cast<double>(st.vpin[i]);
                sbuf[base + 3] = static_cast<double>(st.p_hat_tox[i]);
                sbuf[base + 4] = static_cast<double>(st.c_graph[i]);
                sbuf[base + 5] = static_cast<double>(st.s_t[i]);
                sbuf[base + 6] = static_cast<double>(st.t_exit_s[i]);
                sbuf[base + 7] = st.exec_bid_px[i];
                sbuf[base + 8] = st.exec_ask_px[i];
                sbuf[base + 9] = st.inv_qty[i];
                sbuf[base + 10] = st.best_bid[i];
                sbuf[base + 11] = st.best_ask[i];
                sbuf[base + 12] = st.micro_mx_px[i];
                sbuf[base + 13] = st.micro_bn_px[i];
                sbuf[base + 14] = static_cast<double>(st.spread_bps[i]);
                sbuf[base + 15] = static_cast<double>(st.ofi_norm[i]);
                sbuf[base + 16] = static_cast<double>(st.kf_vel_bps[i]);
                sbuf[base + 17] = static_cast<double>(st.lead_delta_bps[i]);
                sbuf[base + 18] = static_cast<double>(st.basis_ema_bps[i]);
                sbuf[base + 19] = st.anchor_price[i];
                sbuf[base + 20] = static_cast<double>(st.dynamic_min_spread_bps[i]);
                sbuf[base + 21] = static_cast<double>(st.effective_lead_floor_bps[i]);
                sbuf[base + 22] = st.clamped_kelly_notional[i];
                sbuf[base + 23] = static_cast<double>(st.phi_ou[i]);
                sbuf[base + 24] = st.active_bid_px[i];
                sbuf[base + 25] = st.active_ask_px[i];
            }
            env->SetDoubleArrayRegion(symDoubleOut, 0, N_ACTIVE * 26, sbuf);
        } else if (sdLen >= N_ACTIVE * 24) {
            jdouble sbuf[N_ACTIVE * 24]{};
            for (int32_t i = 0; i < N_ACTIVE; ++i) {
                const int32_t base = i * 24;
                sbuf[base + 0] = static_cast<double>(st.kf_x_bps[i]);
                sbuf[base + 1] = static_cast<double>(st.p_whale[i]);
                sbuf[base + 2] = static_cast<double>(st.vpin[i]);
                sbuf[base + 3] = static_cast<double>(st.p_hat_tox[i]);
                sbuf[base + 4] = static_cast<double>(st.c_graph[i]);
                sbuf[base + 5] = static_cast<double>(st.s_t[i]);
                sbuf[base + 6] = static_cast<double>(st.t_exit_s[i]);
                sbuf[base + 7] = st.exec_bid_px[i];
                sbuf[base + 8] = st.exec_ask_px[i];
                sbuf[base + 9] = st.inv_qty[i];
                sbuf[base + 10] = st.best_bid[i];
                sbuf[base + 11] = st.best_ask[i];
                sbuf[base + 12] = st.micro_mx_px[i];
                sbuf[base + 13] = st.micro_bn_px[i];
                sbuf[base + 14] = static_cast<double>(st.spread_bps[i]);
                sbuf[base + 15] = static_cast<double>(st.ofi_norm[i]);
                sbuf[base + 16] = static_cast<double>(st.kf_vel_bps[i]);
                sbuf[base + 17] = static_cast<double>(st.lead_delta_bps[i]);
                sbuf[base + 18] = static_cast<double>(st.basis_ema_bps[i]);
                sbuf[base + 19] = st.anchor_price[i];
                sbuf[base + 20] = static_cast<double>(st.dynamic_min_spread_bps[i]);
                sbuf[base + 21] = static_cast<double>(st.effective_lead_floor_bps[i]);
                sbuf[base + 22] = st.clamped_kelly_notional[i];
                sbuf[base + 23] = static_cast<double>(st.phi_ou[i]);
            }
            env->SetDoubleArrayRegion(symDoubleOut, 0, N_ACTIVE * 24, sbuf);
        }
    }

    if (symIntOut != nullptr && env->GetArrayLength(symIntOut) >= N_ACTIVE * 8) {
        jint ibuf[N_ACTIVE * 8]{};
        for (int32_t i = 0; i < N_ACTIVE; ++i) {
            const int32_t base = i * 8;
            ibuf[base + 0] = st.regime[i];
            ibuf[base + 1] = st.last_action[i];
            ibuf[base + 2] = st.resync_required[i];
            ibuf[base + 3] = st.trending_defense[i];
            ibuf[base + 4] = st.book_valid[i];
            ibuf[base + 5] = st.lead_valid[i];
            ibuf[base + 6] = st.crossed_book[i];
            ibuf[base + 7] = st.reject_code[i];
        }
        env->SetIntArrayRegion(symIntOut, 0, N_ACTIVE * 8, ibuf);
    }
}

JNIEXPORT void JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeSyncAccountBalances(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jdouble freeUsdt,
    jdouble lockedUsdt
) {
    UnifiedKernel* kernel = from_handle(handle);
    if (kernel != nullptr) {
        kernel->sync_account_balances(freeUsdt, lockedUsdt);
    }
}

JNIEXPORT jboolean JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeReconcilePositionSsot(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jdouble freeUsdt,
    jdouble lockedUsdt,
    jint symIdx,
    jdouble invQty,
    jdouble invCostUsdt,
    jlong nowNs
) {
    UnifiedKernel* kernel = from_handle(handle);
    if (kernel == nullptr) return JNI_FALSE;
    return kernel->reconcile_position_ssot(freeUsdt, lockedUsdt, symIdx, invQty, invCostUsdt, nowNs)
        ? JNI_TRUE
        : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeOnExternalOrderCancel(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint symIdx
) {
    UnifiedKernel* kernel = from_handle(handle);
    if (kernel != nullptr) {
        kernel->on_external_order_cancel(symIdx);
    }
}

} // extern "C"
