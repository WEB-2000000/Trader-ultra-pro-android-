#pragma once

#include "kernel_types.hpp"

#include <cctype>
#include <cstdint>
#include <cstring>

namespace sovereign {

enum ParsedMsgType : int32_t {
    MSG_UNKNOWN = 0,
    MSG_BINANCE_BOOK_TICKER = 1,
    MSG_BINANCE_AGG_TRADE = 2,
    MSG_MEXC_BOOK_TICKER = 3,
    MSG_MEXC_DEAL = 4
};

inline constexpr int32_t CPP_MAX_DEALS_BATCH = 16;

struct ParsedFrame {
    ParsedMsgType type = MSG_UNKNOWN;
    int32_t sym = -1;
    double bid_px = 0.0;
    double bid_qty = 0.0;
    double ask_px = 0.0;
    double ask_qty = 0.0;
    double trade_px = 0.0;
    double trade_qty = 0.0;
    bool is_buy_aggressor = true;
    int64_t event_ts_ms = 0;
    int32_t deal_count = 0;
    double deal_px[CPP_MAX_DEALS_BATCH]{};
    double deal_qty[CPP_MAX_DEALS_BATCH]{};
    uint8_t deal_is_buy[CPP_MAX_DEALS_BATCH]{};
};

// Zero-allocation ASCII JSON + MEXC PushDataV3ApiWrapper Protobuf Scanner
class AsciiFeedParser {
public:
    static inline int32_t match_symbol(const char* ptr, int32_t len) noexcept {
        if (!ptr || len < 6) return -1;
        auto eq6 = [&](const char* lit) noexcept -> bool {
            for (int32_t i = 0; i < 6; ++i) {
                if (std::toupper(static_cast<unsigned char>(ptr[i])) != lit[i]) return false;
            }
            return true;
        };
        auto eq7 = [&](const char* lit) noexcept -> bool {
            for (int32_t i = 0; i < 7; ++i) {
                if (std::toupper(static_cast<unsigned char>(ptr[i])) != lit[i]) return false;
            }
            return true;
        };
        if (len == 7) {
            if (eq7("BTCUSDT")) return 0;
            if (eq7("ETHUSDT")) return 1;
            if (eq7("SOLUSDT")) return 2;
            if (eq7("BNBUSDT")) return 4;
            if (eq7("XRPUSDT")) return 5;
            if (eq7("SUIUSDT")) return 6;
            if (eq7("ADAUSDT")) return 9;
        }
        if (len == 8) {
            auto eq8 = [&](const char* lit) noexcept -> bool {
                for (int32_t i = 0; i < 8; ++i) {
                    if (std::toupper(static_cast<unsigned char>(ptr[i])) != lit[i]) return false;
                }
                return true;
            };
            if (eq8("NEARUSDT")) return 3;
            if (eq8("AVAXUSDT")) return 7;
            if (eq8("LINKUSDT")) return 8;
        }
        if (len > 8) {
            if (eq7("BTCUSDT")) return 0;
            if (eq7("ETHUSDT")) return 1;
            if (eq7("SOLUSDT")) return 2;
            if (eq7("BNBUSDT")) return 4;
            if (eq7("XRPUSDT")) return 5;
            if (eq7("SUIUSDT")) return 6;
            if (eq7("ADAUSDT")) return 9;
            auto eq8 = [&](const char* lit) noexcept -> bool {
                for (int32_t i = 0; i < 8; ++i) {
                    if (std::toupper(static_cast<unsigned char>(ptr[i])) != lit[i]) return false;
                }
                return true;
            };
            if (eq8("NEARUSDT")) return 3;
            if (eq8("AVAXUSDT")) return 7;
            if (eq8("LINKUSDT")) return 8;
        }
        if (len == 6 && eq6("BTCUSD")) return 0;
        return -1;
    }

    static inline double parse_fast_double(const char* buf, int32_t start, int32_t end) noexcept {
        if (start >= end) return 0.0;
        double val = 0.0;
        double frac = 0.0;
        double div = 1.0;
        bool in_frac = false;
        for (int32_t i = start; i < end; ++i) {
            const char c = buf[i];
            if (c >= '0' && c <= '9') {
                const double d = static_cast<double>(c - '0');
                if (!in_frac) {
                    val = val * 10.0 + d;
                } else {
                    frac = frac * 10.0 + d;
                    div *= 10.0;
                }
            } else if (c == '.' && !in_frac) {
                in_frac = true;
            } else if (c == '"') {
                continue;
            } else {
                break;
            }
        }
        return val + (frac / div);
    }

    static inline int64_t parse_fast_int64(const char* buf, int32_t start, int32_t end) noexcept {
        if (start >= end) return 0;
        int64_t val = 0;
        for (int32_t i = start; i < end; ++i) {
            const char c = buf[i];
            if (c >= '0' && c <= '9') {
                val = val * 10LL + static_cast<int64_t>(c - '0');
            } else {
                break;
            }
        }
        return val;
    }

    static inline int32_t find_key(const char* buf, int32_t len, const char* key, int32_t key_len, int32_t from = 0) noexcept {
        for (int32_t i = from; i <= len - key_len; ++i) {
            if (std::memcmp(buf + i, key, static_cast<size_t>(key_len)) == 0) {
                return i + key_len;
            }
        }
        return -1;
    }

    static inline double parse_json_num_after(const char* buf, int32_t len, const char* key, int32_t key_len, int32_t from = 0) noexcept {
        int32_t p = find_key(buf, len, key, key_len, from);
        if (p < 0) return 0.0;
        while (p < len && (buf[p] == ':' || buf[p] == ' ' || buf[p] == '"')) ++p;
        int32_t end = p;
        while (end < len && ((buf[end] >= '0' && buf[end] <= '9') || buf[end] == '.')) ++end;
        return parse_fast_double(buf, p, end);
    }

    static inline int64_t parse_json_long_after(const char* buf, int32_t len, const char* key, int32_t key_len, int32_t from = 0) noexcept {
        int32_t p = find_key(buf, len, key, key_len, from);
        if (p < 0) return 0;
        while (p < len && (buf[p] == ':' || buf[p] == ' ' || buf[p] == '"')) ++p;
        int32_t end = p;
        while (end < len && (buf[end] >= '0' && buf[end] <= '9')) ++end;
        return parse_fast_int64(buf, p, end);
    }

    static inline bool scan(const uint8_t* raw, int32_t len, ParsedFrame& out) noexcept {
        out = ParsedFrame{};
        if (!raw || len <= 4) return false;
        const char* buf = reinterpret_cast<const char*>(raw);

        int32_t first_idx = 0;
        while (first_idx < len && (buf[first_idx] == ' ' || buf[first_idx] == '\n' || buf[first_idx] == '\r' || buf[first_idx] == '\t')) {
            ++first_idx;
        }
        if (first_idx >= len) return false;

        // 1. ASCII JSON payloads (Binance combined or MEXC JSON)
        if (buf[first_idx] == '{') {
            const bool is_binance =
                find_key(buf, len, "@bookTicker", 11) >= 0 ||
                find_key(buf, len, "@aggTrade", 9) >= 0 ||
                find_key(buf, len, "\"stream\"", 8) >= 0 ||
                find_key(buf, len, "\"E\"", 3) >= 0;
            const int32_t sym_pos = find_key(buf, len, "\"s\":\"", 5);
            if (sym_pos >= 0) {
                int32_t sym_end = sym_pos;
                while (sym_end < len && buf[sym_end] != '"') ++sym_end;
                out.sym = match_symbol(buf + sym_pos, sym_end - sym_pos);
            }
            if (out.sym < 0) return false;

            if (is_binance) {
                if (find_key(buf, len, "aggTrade", 8) >= 0 || find_key(buf, len, "\"p\"", 3) >= 0) {
                    out.type = MSG_BINANCE_AGG_TRADE;
                    out.trade_px = parse_json_num_after(buf, len, "\"p\"", 3);
                    out.trade_qty = parse_json_num_after(buf, len, "\"q\"", 3);
                    out.event_ts_ms = parse_json_long_after(buf, len, "\"T\"", 3);
                    if (out.event_ts_ms <= 0) out.event_ts_ms = parse_json_long_after(buf, len, "\"E\"", 3);
                    const int32_t mpos = find_key(buf, len, "\"m\":", 4);
                    out.is_buy_aggressor = !(mpos >= 0 && mpos < len && buf[mpos] == 't');
                    return out.trade_px > 0.0 && out.trade_qty > 0.0;
                }
                out.type = MSG_BINANCE_BOOK_TICKER;
                out.bid_px = parse_json_num_after(buf, len, "\"b\"", 3);
                out.bid_qty = parse_json_num_after(buf, len, "\"B\"", 3);
                out.ask_px = parse_json_num_after(buf, len, "\"a\"", 3);
                out.ask_qty = parse_json_num_after(buf, len, "\"A\"", 3);
                out.event_ts_ms = parse_json_long_after(buf, len, "\"E\"", 3);
                if (out.bid_qty <= 0.0) out.bid_qty = 1.0;
                if (out.ask_qty <= 0.0) out.ask_qty = 1.0;
                return out.bid_px > 0.0 && out.ask_px > 0.0;
            } else {
                const bool is_mexc_book =
                    find_key(buf, len, "public.bookTicker", 17) >= 0 ||
                    find_key(buf, len, "aggre.bookTicker", 16) >= 0;
                const bool is_mexc_deal =
                    !is_mexc_book &&
                    (find_key(buf, len, "public.deals", 12) >= 0 ||
                     find_key(buf, len, "aggre.deals", 11) >= 0 ||
                     find_key(buf, len, "deals", 5) >= 0);
                if (is_mexc_deal) {
                    out.type = MSG_MEXC_DEAL;
                    out.trade_px = parse_json_num_after(buf, len, "\"p\"", 3);
                    out.trade_qty = parse_json_num_after(buf, len, "\"v\"", 3);
                    out.event_ts_ms = parse_json_long_after(buf, len, "\"t\"", 3);
                    const int32_t spos = find_key(buf, len, "\"S\":", 4);
                    out.is_buy_aggressor = !(spos >= 0 && spos < len && buf[spos] == '2');
                    if (out.trade_px > 0.0 && out.trade_qty > 0.0) {
                        out.deal_count = 1;
                        out.deal_px[0] = out.trade_px;
                        out.deal_qty[0] = out.trade_qty;
                        out.deal_is_buy[0] = out.is_buy_aggressor ? 1U : 0U;
                        return true;
                    }
                    return false;
                }
                if (is_mexc_book || find_key(buf, len, "\"b\"", 3) >= 0) {
                    out.type = MSG_MEXC_BOOK_TICKER;
                    out.bid_px = parse_json_num_after(buf, len, "\"b\"", 3);
                    out.bid_qty = parse_json_num_after(buf, len, "\"B\"", 3);
                    out.ask_px = parse_json_num_after(buf, len, "\"a\"", 3);
                    out.ask_qty = parse_json_num_after(buf, len, "\"A\"", 3);
                    out.event_ts_ms = parse_json_long_after(buf, len, "\"t\"", 3);
                    if (out.bid_qty <= 0.0) out.bid_qty = 1.0;
                    if (out.ask_qty <= 0.0) out.ask_qty = 1.0;
                    return out.bid_px > 0.0 && out.ask_px > 0.0;
                }
                return false;
            }
        }

        // 2. MEXC PushDataV3ApiWrapper binary protobuf frame
        return scan_mexc_protobuf(raw, len, out);
    }

private:
    static inline bool read_varint(const uint8_t* data, int32_t len, int32_t& pos, uint64_t& val) noexcept {
        val = 0;
        int32_t shift = 0;
        while (pos < len && shift < 64) {
            const uint8_t b = data[pos++];
            val |= static_cast<uint64_t>(b & 0x7FU) << shift;
            if ((b & 0x80U) == 0U) return true;
            shift += 7;
        }
        return false;
    }

    static inline bool scan_mexc_protobuf(const uint8_t* data, int32_t len, ParsedFrame& out) noexcept {
        int32_t pos = 0;
        int32_t ch_off = -1, ch_len = 0;
        int32_t book_off = -1, book_len = 0;
        int32_t deals_off = -1, deals_len = 0;
        int64_t create_ts = 0, send_ts = 0;

        while (pos < len) {
            uint64_t tag = 0;
            if (!read_varint(data, len, pos, tag)) return false;
            const uint32_t field = static_cast<uint32_t>(tag >> 3);
            const uint32_t wire = static_cast<uint32_t>(tag & 0x7ULL);
            if (wire == 0U) {
                uint64_t v = 0;
                if (!read_varint(data, len, pos, v)) return false;
                if (field == 5U) create_ts = static_cast<int64_t>(v);
                else if (field == 6U) send_ts = static_cast<int64_t>(v);
            } else if (wire == 2U) {
                uint64_t slen = 0;
                if (!read_varint(data, len, pos, slen) || slen > static_cast<uint64_t>(len - pos)) return false;
                const int32_t s = pos;
                const int32_t l = static_cast<int32_t>(slen);
                pos += l;
                if (field == 1U) {
                    ch_off = s;
                    ch_len = l;
                } else if ((field == 2U || field == 3U) && out.sym < 0) {
                    out.sym = match_symbol(reinterpret_cast<const char*>(data + s), l);
                } else if (field == 302U || field == 315U) {
                    book_off = s;
                    book_len = l;
                } else if (field == 301U || field == 314U) {
                    deals_off = s;
                    deals_len = l;
                }
            } else if (wire == 1U) {
                if (pos + 8 > len) return false;
                pos += 8;
            } else if (wire == 5U) {
                if (pos + 4 > len) return false;
                pos += 4;
            } else {
                return false;
            }
        }

        if (out.sym < 0 && ch_off >= 0) {
            int32_t at_pos = ch_off + ch_len - 1;
            while (at_pos >= ch_off && data[at_pos] != '@') --at_pos;
            if (at_pos >= ch_off && at_pos + 1 < ch_off + ch_len) {
                out.sym = match_symbol(
                    reinterpret_cast<const char*>(data + at_pos + 1),
                    (ch_off + ch_len) - (at_pos + 1)
                );
            }
        }
        if (out.sym < 0) return false;
        out.event_ts_ms = (send_ts > 0) ? send_ts : create_ts;

        if (book_off >= 0) {
            int32_t p = book_off;
            const int32_t end = book_off + book_len;
            while (p < end) {
                uint64_t tag = 0;
                if (!read_varint(data, end, p, tag)) break;
                const uint32_t f = static_cast<uint32_t>(tag >> 3);
                const uint32_t w = static_cast<uint32_t>(tag & 0x7ULL);
                if (w == 0U) {
                    uint64_t v = 0;
                    if (!read_varint(data, end, p, v)) break;
                    continue;
                } else if (w == 1U) {
                    if (p + 8 > end) break;
                    p += 8;
                    continue;
                } else if (w == 5U) {
                    if (p + 4 > end) break;
                    p += 4;
                    continue;
                } else if (w != 2U) {
                    break;
                }
                uint64_t slen = 0;
                if (!read_varint(data, end, p, slen) || slen > static_cast<uint64_t>(end - p)) break;
                const int32_t s = p;
                const int32_t l = static_cast<int32_t>(slen);
                p += l;
                const double dv = parse_fast_double(reinterpret_cast<const char*>(data), s, s + l);
                if (f == 1U) out.bid_px = dv;
                else if (f == 2U) out.bid_qty = dv;
                else if (f == 3U) out.ask_px = dv;
                else if (f == 4U) out.ask_qty = dv;
            }
            if (out.bid_qty <= 0.0) out.bid_qty = 1.0;
            if (out.ask_qty <= 0.0) out.ask_qty = 1.0;
            out.type = MSG_MEXC_BOOK_TICKER;
            return out.bid_px > 0.0 && out.ask_px > 0.0;
        }

        if (deals_off >= 0) {
            int32_t p = deals_off;
            const int32_t end = deals_off + deals_len;
            while (p < end) {
                uint64_t tag = 0;
                if (!read_varint(data, end, p, tag)) break;
                const uint32_t f = static_cast<uint32_t>(tag >> 3);
                const uint32_t w = static_cast<uint32_t>(tag & 0x7ULL);
                if (w == 2U && f == 1U) {
                    uint64_t slen = 0;
                    if (!read_varint(data, end, p, slen) || slen > static_cast<uint64_t>(end - p)) break;
                    int32_t dp = p;
                    const int32_t dend = p + static_cast<int32_t>(slen);
                    p = dend;
                    if (out.deal_count < CPP_MAX_DEALS_BATCH) {
                        double px = 0.0, qty = 0.0;
                        uint64_t trade_type = 1ULL;
                        while (dp < dend) {
                            uint64_t dt = 0;
                            if (!read_varint(data, dend, dp, dt)) break;
                            const uint32_t df = static_cast<uint32_t>(dt >> 3);
                            const uint32_t dw = static_cast<uint32_t>(dt & 0x7ULL);
                            if (dw == 0U) {
                                uint64_t iv = 0;
                                if (!read_varint(data, dend, dp, iv)) break;
                                if (df == 3U) trade_type = iv;
                            } else if (dw == 2U) {
                                uint64_t dlen = 0;
                                if (!read_varint(data, dend, dp, dlen) || dlen > static_cast<uint64_t>(dend - dp)) break;
                                const double dv = parse_fast_double(reinterpret_cast<const char*>(data), dp, dp + static_cast<int32_t>(dlen));
                                dp += static_cast<int32_t>(dlen);
                                if (df == 1U) px = dv;
                                else if (df == 2U) qty = dv;
                            } else if (dw == 1U) {
                                if (dp + 8 > dend) break;
                                dp += 8;
                            } else if (dw == 5U) {
                                if (dp + 4 > dend) break;
                                dp += 4;
                            } else break;
                        }
                        if (px > 0.0 && qty > 0.0) {
                            const int32_t idx = out.deal_count++;
                            out.deal_px[idx] = px;
                            out.deal_qty[idx] = qty;
                            out.deal_is_buy[idx] = (trade_type != 2ULL) ? 1U : 0U;
                            if (idx == 0) {
                                out.trade_px = px;
                                out.trade_qty = qty;
                                out.is_buy_aggressor = (trade_type != 2ULL);
                            }
                        }
                    }
                } else if (w == 0U) {
                    uint64_t v = 0;
                    if (!read_varint(data, end, p, v)) break;
                } else if (w == 2U) {
                    uint64_t slen = 0;
                    if (!read_varint(data, end, p, slen) || slen > static_cast<uint64_t>(end - p)) break;
                    p += static_cast<int32_t>(slen);
                } else if (w == 1U) {
                    if (p + 8 > end) break;
                    p += 8;
                } else if (w == 5U) {
                    if (p + 4 > end) break;
                    p += 4;
                } else break;
            }
            out.type = MSG_MEXC_DEAL;
            return out.deal_count > 0;
        }

        return false;
    }
};

} // namespace sovereign
