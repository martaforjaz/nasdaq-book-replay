#include "book.hpp"
#include <array>
#include <chrono>
#include <cstdio>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <string>

using namespace itch;

struct Timer {
    using Clock = std::chrono::steady_clock;
    mutable std::vector<u32> histogram = std::vector<u32>(1'000'001);
    struct Interval {
        const Timer& timer;
        Clock::time_point start = Clock::now();
        ~Interval() {
            auto dt = std::chrono::duration_cast<std::chrono::nanoseconds>(Clock::now() - start).count();
            timer.histogram[std::min<std::size_t>(dt, 1'000'000)]++;
        }
    };
    Interval frame() const { return {*this}; }
    u32 percentile(u64 count, u32 milli) const {
        auto target = (count * milli + 999) / 1000;
        u64 seen = 0;
        for (u32 i = 0; i < 1'000'000; i++) {
            seen += histogram[i];
            if (seen >= target) return i;
        }
        throw std::runtime_error("latency exceeds histogram");
    }
};

struct Audit {
    Digest digest;
    u64 levels = 0;
    std::array<byte, 30> data{};
    const byte* read(std::size_t n) {
        require(std::fread(data.data(), 1, n, stdin) == n, "truncated Java parity stream");
        return data.data();
    }
    void operator()(u64 frame, const byte* msg, u16 locate, u64 symbol, const Quote& q) {
        const auto* p = read(30);
        Quote expected{be32(p + 6), be32(p + 10), be64(p + 14), be64(p + 22)};
        if (be32(p) != frame || be16(p + 4) != locate || q != expected)
            throw std::runtime_error("quote mismatch at frame " + std::to_string(frame));
        digest(frame, msg, locate, symbol, q);
    }
    void side(const Levels& prices, bool buy) {
        require(be32(read(4)) == prices.size(), "final depth mismatch");
        for (std::size_t i = 0; i < prices.size(); i++) {
            const auto* p = read(12);
            Level level = prices.rank(i);
            require((buy ? level.key : ~level.key) == be32(p) && level.shares == be64(p + 4),
                    "final price or volume mismatch");
            ++levels;
        }
    }
    void finish(const Book& book, u64 frames) {
        require(be32(read(4)) == frames, "message count mismatch");
        require(be32(read(4)) == book.live(), "open count mismatch");
        for (u32 i = 0; i < book.live(); i++) {
            const auto* p = read(19);
            auto order = book.find(be64(p));
            require(order && order->locate == be16(p + 8) && order->buy == p[10]
                    && order->price == be32(p + 11) && order->shares == be32(p + 15),
                    "final order mismatch");
        }
        for (int i = 0; i < 65536; i++) {
            const auto& stock = book.stock(i);
            require(stock.listed == read(1)[0], "directory mismatch");
            if (!stock.listed) continue;
            require(stock.symbol == be64(read(8)), "symbol mismatch");
            side(stock.bids, true);
            side(stock.asks, false);
        }
        require(std::fgetc(stdin) == EOF && !std::ferror(stdin), "unexpected trailing data");
        std::cout << "frames=" << frames << " quotes=" << digest.updates << " orders=" << book.live()
                  << " levels=" << levels << " digest=" << std::hex << digest.value << " differences=0\n";
    }
};

struct Export {
    std::ofstream file;
    u64 ticker, fromNs, selected = 0;
    Quote last{};
    Export(std::string symbol, u64 start, const char* target) : file(target), fromNs(start) {
        require(!symbol.empty() && symbol.size() <= 8 && file.good(), "invalid export arguments");
        symbol.resize(8, ' ');
        ticker = be64(reinterpret_cast<const byte*>(symbol.data()));
        file << "ns,bid,ask,bid_shares,ask_shares\n";
    }
    void operator()(u64, const byte* message, u16, u64 symbol, const Quote& q) {
        if (symbol != ticker) return;
        u64 ns = be64(message + 3) & 0xffffffffffffULL;
        if (ns < fromNs || q.bid == 0 || q.ask <= q.bid || q == last) return;
        file << ns << ',' << q.bid << ',' << q.ask << ',' << q.bids << ',' << q.asks << '\n';
        last = q;
        ++selected;
    }
};

int main(int argc, char** argv) try {
    require(argc >= 3, "replay audit|bench|quotes FILE ...");
    std::ifstream stream(argv[2], std::ios::binary | std::ios::ate);
    auto length = stream.tellg();
    require(length > 0, "empty or missing input");
    std::vector<byte> raw(static_cast<std::size_t>(length));
    stream.seekg(0).read(reinterpret_cast<char*>(raw.data()), length);
    require(stream.good(), "cannot load archive");
    std::string mode = argv[1];
    if (mode == "audit") {
        Book book;
        Audit audit;
        auto frames = book.replay(raw, audit);
        audit.finish(book, frames);
    } else if (mode == "tail" && argc == 5) {
        Timer clock;
        for (int j = 0; j < 500000; j++) { auto interval = clock.frame(); }
        int warmups = std::stoi(argv[3]), rounds = std::stoi(argv[4]);
        for (int i = -warmups; i < rounds; ++i) {
            Book book;
            Digest sink;
            Timer timer;
            u64 frames = book.replay(raw, sink, timer);
            if (i >= 0) std::cout << (i + 1) << ',' << timer.percentile(frames, 950)
                                  << ',' << timer.percentile(frames, 990) << ',' << timer.percentile(frames, 999)
                                  << ',' << clock.percentile(500000, 990) << ',' << sink.updates
                                  << ',' << std::hex << sink.value << std::dec << ',' << book.live() << '\n';
        }
    } else if (mode == "bench" && argc == 5) {
        using namespace std::chrono;
        int warmups = std::stoi(argv[3]), rounds = std::stoi(argv[4]);
        for (int i = -warmups; i < rounds; i++) {
            auto start = steady_clock::now();
            Book book;
            Digest sink;
            book.replay(raw, sink);
            auto elapsed = duration_cast<nanoseconds>(steady_clock::now() - start).count();
            if (i >= 0) std::cout << (i + 1) << ',' << elapsed << ',' << sink.updates << ','
                                  << std::hex << std::setw(16) << std::setfill('0') << sink.value
                                  << std::dec << ',' << book.live() << '\n';
        }
    } else if (mode == "quotes" && argc == 6) {
        Export output(argv[3], std::stoull(argv[4]), argv[5]);
        Book().replay(raw, output);
        output.file.close();
        require(output.file.good() && output.selected, "empty or failed quote export");
        std::cout << "symbol=" << argv[3] << " observations=" << output.selected << '\n';
    } else {
        throw std::runtime_error("audit FILE | bench FILE WARMUP ROUNDS | quotes FILE SYMBOL START_NS OUTPUT");
    }
} catch (const std::exception& error) {
    std::cerr << error.what() << '\n';
    return 1;
}
