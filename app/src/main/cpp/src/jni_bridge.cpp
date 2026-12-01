#include <jni.h>
#include <cstdint>
#include <new>

#include "unified_kernel.hpp"
#include "ascii_feed_parser.hpp"

using sovereign::AsciiFeedParser;
using sovereign::KernelState;
using sovereign::N_ACTIVE;
using sovereign::ParsedFrame;
using sovereign::UnifiedKernel;

namespace {

inline UnifiedKernel* from_handle(jlong handle) noexcept {
    return reinterpret_cast<UnifiedKernel*>(static_cast<uintptr_t>(handle));
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeCreateKernel(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jdouble initialCapitalUsdt
) {
    UnifiedKernel* kernel = new (std::nothrow) UnifiedKernel(initialCapitalUsdt);
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(kernel));
}

JNIEXPORT void JNICALL
Java_com_sovereign_protocol_engine_NativeKernelBridge_nativeDestroyKernel(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    UnifiedKernel* kernel = from_handle(handle);
    if (kernel != nullptr) {
        delete kernel;
    }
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
    if (!AsciiFeedParser::scan(static_cast<const uint8_t*>(raw), length, frame)) {
        return 0;
    }

    switch (frame.type) {
        case sovereign::MSG_BINANCE_BOOK_TICKER:
            kernel->on_binance_book(frame.sym, frame.bid_px, frame.bid_qty, frame.ask_px, frame.ask_qty, nowNs);
            return 0;
        case sovereign::MSG_BINANCE_AGG_TRADE:
            kernel->on_trade(frame.sym, frame.trade_px, frame.trade_qty, frame.is_buy_aggressor, true, nowNs);
            return 0;
        case sovereign::MSG_MEXC_BOOK_TICKER:
            return kernel->on_tick(frame.sym, frame.bid_px, frame.bid_qty, frame.ask_px, frame.ask_qty, nowNs);
        case sovereign::MSG_MEXC_DEAL:
            if (frame.deal_count <= 1) {
                kernel->on_trade(frame.sym, frame.trade_px, frame.trade_qty, frame.is_buy_aggressor, false, nowNs);
            } else {
                for (int32_t d = 0; d < frame.deal_count; ++d) {
                    kernel->on_trade(frame.sym, frame.deal_px[d], frame.deal_qty[d], frame.deal_is_buy[d] != 0U, false, nowNs);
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
    if (!AsciiFeedParser::scan(static_cast<const uint8_t*>(raw), length, frame)) {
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
            kernel->on_trade(frame.sym, frame.trade_px, frame.trade_qty, frame.is_buy_aggressor, true, nowNs);
            break;
        case sovereign::MSG_MEXC_BOOK_TICKER:
            action = kernel->on_tick(frame.sym, frame.bid_px, frame.bid_qty, frame.ask_px, frame.ask_qty, nowNs);
            break;
        case sovereign::MSG_MEXC_DEAL:
            if (frame.deal_count <= 1) {
                kernel->on_trade(frame.sym, frame.trade_px, frame.trade_qty, frame.is_buy_aggressor, false, nowNs);
            } else {
                for (int32_t d = 0; d < frame.deal_count; ++d) {
                    kernel->on_trade(frame.sym, frame.deal_px[d], frame.deal_qty[d], frame.deal_is_buy[d] != 0U, false, nowNs);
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
    return kernel->on_tick(symIdx, bidPx, bidQty, askPx, askQty, nowNs);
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

} // extern "C"
