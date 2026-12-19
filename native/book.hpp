#pragma once

#include <algorithm>
#include <bit>
#include <cstdint>
#include <cstring>
#include <limits>
#include <span>
#include <stdexcept>
#include <vector>

namespace itch {
using byte = std::uint8_t;
using u16 = std::uint16_t;
using u32 = std::uint32_t;
using u64 = std::uint64_t;

// Unaligned big-endian fields. The dispatcher checks frame length before every read.
inline u16 be16(const byte* p) { return (u16(p[0]) << 8) | p[1]; }
inline u32 be32(const byte* p) {
    u32 x;
    std::memcpy(&x, p, sizeof(x));
    if constexpr (std::endian::native == std::endian::little) return __builtin_bswap32(x);
    return x;
}
inline u64 be64(const byte* p) {
    u64 x;
    std::memcpy(&x, p, sizeof(x));
    if constexpr (std::endian::native == std::endian::little) return __builtin_bswap64(x);
    return x;
}

inline void require(bool valid, const char* reason) {
    if (!valid) [[unlikely]] throw std::runtime_error(reason);
}

struct Quote {
    u32 bid, ask;
    u64 bids, asks;
    bool operator==(const Quote&) const = default;
};

struct Digest {
    u64 value = 0, updates = 0;
    void operator()(u64, const byte*, u16 locate, u64, const Quote& q) {
        ++updates;
        value = std::rotl(value ^ locate, 17) + 31ULL * q.bid + q.bids;
        value = std::rotl(value, 13) + 31ULL * q.ask + q.asks;
    }
};

struct Level {
    u64 shares;
    u32 key;
};

class Levels {
    std::vector<Level> levels;
public:
    // Complement ask prices to place the best price at the back on either side.
    void change(u32 key, std::int64_t delta) {
        auto it = levels.end();
        if (!levels.empty() && key <= levels.back().key) {
            it = key == levels.back().key ? levels.end() - 1 :
                    std::lower_bound(levels.begin(), levels.end() - 1, key,
                            [](const Level& x, u32 y) { return x.key < y; });
        }
        if (it == levels.end() || it->key != key) {
            require(delta > 0, "missing price level");
            levels.insert(it, {u64(delta), key});
        } else if (delta < 0) {
            require(it->shares >= u64(-delta), "negative depth");
            it->shares -= u64(-delta);
            if (it->shares == 0) levels.erase(it);
        } else {
            require(it->shares <= std::numeric_limits<u64>::max() - u64(delta), "depth overflow");
            it->shares += u64(delta);
        }
    }
    std::size_t size() const { return levels.size(); }
    const Level& rank(std::size_t i) const { return levels.at(levels.size() - 1 - i); }
    Level best(u32 emptyKey) const { return levels.empty() ? Level{0, emptyKey} : levels.back(); }
};

struct Stock {
    Levels bids, asks;
    u64 symbol = 0;
    bool listed = false;
    Quote quote() const {
        auto b = bids.best(0), a = asks.best(~u32(0));
        return {b.key, ~a.key, b.shares, a.shares};
    }
};

// Use 32-bit slot numbers instead of pointers. Vector growth cannot invalidate links.
struct Order {
    u64 id;
    u32 price, shares, next;
    u16 locate;
    bool buy;
};

class Book {
    std::vector<Stock> stocks = std::vector<Stock>(65536);
    std::vector<u32> heads = std::vector<u32>(16384);
    std::vector<Order> orders = std::vector<Order>(1); // slot zero is null
    u32 free = 0, open = 0;

    u32 bucket(u64 id) const { return (u32(id) ^ u32(id >> 32)) & (heads.size() - 1); }

    void grow() {
        std::vector<u32> old(heads.size() * 2);
        old.swap(heads);
        for (auto slot : old) {
            while (slot != 0) {
                auto& order = orders[slot];
                auto next = order.next;
                auto& head = heads[bucket(order.id)];
                order.next = head;
                head = slot;
                slot = next;
            }
        }
    }

    void adjust(const Order& o, std::int64_t delta) {
        auto& stock = stocks[o.locate];
        if (o.buy) stock.bids.change(o.price, delta);
        else stock.asks.change(~o.price, delta);
    }

    void add(u16 locate, u64 id, bool buy, u32 price, u32 qty) {
        require(price && qty && !find(id), "invalid or duplicate add");
        if (open == heads.size()) grow();
        auto& head = heads[bucket(id)];
        u32 slot = free;
        if (slot) {
            free = orders[slot].next;
            orders[slot] = {id, price, qty, head, locate, buy};
        } else {
            require(orders.size() < std::numeric_limits<u32>::max(), "order capacity");
            slot = u32(orders.size());
            orders.push_back({id, price, qty, head, locate, buy});
        }
        head = slot;
        ++open;
        adjust(orders[slot], qty);
    }

    bool reduce(u16 locate, u64 id, u32 qty, bool removeAll) {
        auto* link = &heads[bucket(id)];
        while (*link && orders[*link].id != id) link = &orders[*link].next;
        require(*link && orders[*link].locate == locate, "missing order");
        u32 slot = *link;
        auto& order = orders[slot];
        if (removeAll) qty = order.shares;
        require(qty && qty <= order.shares, "invalid reduction");
        adjust(order, -std::int64_t(qty));
        order.shares -= qty;
        if (order.shares == 0) {
            *link = order.next;
            order.next = free;
            free = slot;
            --open;
        }
        return order.buy;
    }

public:
    struct Untimed {
        struct Interval {};
        Interval frame() const { return {}; }
    };

    u32 live() const { return open; }
    const Stock& stock(u16 locate) const { return stocks[locate]; }
    const Order* find(u64 id) const {
        for (auto at = heads[bucket(id)]; at; at = orders[at].next)
            if (orders[at].id == id) return &orders[at];
        return nullptr;
    }

    template <typename Sink, typename Timer = Untimed>
    u64 replay(std::span<const byte> bytes, Sink& sink, const Timer& timer = {}) {
        u64 frames = 0;
        while (!bytes.empty()) {
            [[maybe_unused]] auto interval = timer.frame();
            require(bytes.size() >= 2, "short header");
            const auto size = be16(bytes.data());
            require(size >= 11 && size + 2u <= bytes.size(), "short frame");
            const auto* p = bytes.data() + 2;
            bytes = bytes.subspan(size + 2);
            ++frames;
            const u16 locate = be16(p + 1);
            auto& s = stocks[locate];
            switch (p[0]) {
                case 'R':
                    require(size == 39, "invalid directory length");
                    require(!s.listed || s.symbol == be64(p + 11), "directory conflict");
                    s.symbol = be64(p + 11);
                    s.listed = true;
                    continue;
                case 'A': case 'F':
                    require(size == (p[0] == 'A' ? 36 : 40), "invalid add length");
                    require(s.listed && s.symbol == be64(p + 24), "wrong stock");
                    require(p[19] == 'B' || p[19] == 'S', "wrong side");
                    add(locate, be64(p + 11), p[19] == 'B', be32(p + 32), be32(p + 20));
                    break;
                case 'C': case 'E': case 'X':
                    require(size == (p[0] == 'C' ? 36 : p[0] == 'E' ? 31 : 23), "invalid reduction length");
                    reduce(locate, be64(p + 11), be32(p + 19), false);
                    break;
                case 'D':
                    require(size == 19, "invalid deletion length");
                    reduce(locate, be64(p + 11), 0, true);
                    break;
                case 'U': {
                    require(size == 35, "invalid replacement length");
                    u64 replacement = be64(p + 19);
                    u32 shares = be32(p + 27), price = be32(p + 31);
                    require(!find(replacement) && shares && price, "invalid replacement");
                    bool buy = reduce(locate, be64(p + 11), 0, true);
                    add(locate, replacement, buy, price, shares);
                    break;
                }
                case 'S': case 'H': case 'Y': case 'L': case 'V': case 'W': case 'K': case 'J':
                case 'h': case 'P': case 'Q': case 'B': case 'I': case 'N': case 'O':
                    continue;
                default: throw std::runtime_error("unknown ITCH type");
            }
            sink(frames, p, locate, s.symbol, s.quote());
        }
        return frames;
    }
};
} // namespace itch
