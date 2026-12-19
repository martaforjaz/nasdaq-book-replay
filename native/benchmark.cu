#include "scenarios.hpp"
#include <cuda_runtime.h>
#include <omp.h>
#include <chrono>
#include <numeric>

using namespace scenarios;
using Clock = std::chrono::steady_clock;

static void checked(cudaError_t status) {
    if (status != cudaSuccess) throw std::runtime_error(cudaGetErrorString(status));
}

template <typename T> struct Buffers {
    T *host = nullptr, *device = nullptr;
    size_t bytes;
    explicit Buffers(size_t n) : bytes(n * sizeof(T)) {
        checked(cudaMallocHost(&host, bytes));
        checked(cudaMalloc(&device, bytes));
    }
    Buffers(const Buffers&) = delete;
    Buffers& operator=(const Buffers&) = delete;
    ~Buffers() { cudaFree(device); cudaFreeHost(host); }
};

// Every group uses a contiguous path index. No two threads write the same result or feature.
template <int Width>
__global__ void run_paths(const Event* tape, u32 count, u32 paths, Result* results, Features* features) {
    u32 path = blockIdx.x * blockDim.x + threadIdx.x;
    if (path < paths)
        simulate<Width>(tape, count, path, paths, int(blockIdx.y) * Width, results, features);
}

struct Times {
    double wall_ms;
    float upload = 0, kernel = 0, download = 0;
};

constexpr u32 threads_per_block = 128;

template <int Width> static void resources(const cudaDeviceProp& prop) {
    cudaFuncAttributes stats{};
    int blocks = 0;
    checked(cudaFuncGetAttributes(&stats, run_paths<Width>));
    checked(cudaOccupancyMaxActiveBlocksPerMultiprocessor(&blocks, run_paths<Width>, threads_per_block, 0));
    std::cout << "width=" << Width << " registers_per_thread=" << stats.numRegs
              << " local_bytes_per_thread=" << stats.localSizeBytes << " active_block_limit=" << blocks
              << " theoretical_occupancy=" << (100.0 * blocks * threads_per_block / prop.maxThreadsPerMultiProcessor)
              << "%\n";
}

static double elapsed(Clock::time_point start) {
    return std::chrono::duration<double, std::milli>(Clock::now() - start).count();
}

class Device {
    cudaEvent_t markers[4]{};
    cudaStream_t stream{};
    Buffers<Event> data;
    Buffers<Result> results;
    Buffers<Features> features;
    u32 size, paths;

public:
    Device(const std::vector<Event>& tape, u32 n) :
        data(tape.size()), results(n * arms), features(n), size(u32(tape.size())), paths(n) {
        checked(cudaStreamCreateWithFlags(&stream, cudaStreamNonBlocking));
        for (auto& marker : markers) checked(cudaEventCreate(&marker));
        std::copy(tape.begin(), tape.end(), data.host);
    }
    ~Device() {
        for (auto& marker : markers) cudaEventDestroy(marker);
        cudaStreamDestroy(stream);
    }

    template <int Width> Times run(const Output& expected) {
        constexpr u32 threads = threads_per_block;
        dim3 grid((paths + threads - 1) / threads, arms / Width);
        // Poison outputs before timing so a skipped store cannot pass using an earlier run.
        checked(cudaMemsetAsync(results.device, 0xff, results.bytes, stream));
        checked(cudaMemsetAsync(features.device, 0xff, features.bytes, stream));
        checked(cudaStreamSynchronize(stream));
        auto start = Clock::now();
        checked(cudaEventRecord(markers[0], stream));
        checked(cudaMemcpyAsync(data.device, data.host, data.bytes, cudaMemcpyHostToDevice, stream));
        checked(cudaEventRecord(markers[1], stream));
        run_paths<Width><<<grid, threads, 0, stream>>>(data.device, size, paths, results.device, features.device);
        checked(cudaGetLastError());
        checked(cudaEventRecord(markers[2], stream));
        checked(cudaMemcpyAsync(results.host, results.device, results.bytes, cudaMemcpyDeviceToHost, stream));
        checked(cudaMemcpyAsync(features.host, features.device, features.bytes, cudaMemcpyDeviceToHost, stream));
        checked(cudaEventRecord(markers[3], stream));
        checked(cudaStreamSynchronize(stream));
        Times values{elapsed(start)};
        checked(cudaEventElapsedTime(&values.upload, markers[0], markers[1]));
        checked(cudaEventElapsedTime(&values.kernel, markers[1], markers[2]));
        checked(cudaEventElapsedTime(&values.download, markers[2], markers[3]));
        compare(expected, results.host, features.host);
        return values;
    }
};

static void benchmark(const std::vector<Event>& tape, const std::string& prefix, u32 n, int threads,
                      int rounds, std::ofstream& raw, bool report) {
    Device gpu(tape, n);
    Output reference(n), observed(n);
    cpu<9>(tape, n, reference, 1);
    if (report) summarize(reference, prefix);
    const char* names[] = {"cpu_1", "cpu_omp", "cuda_1", "cuda_3", "cuda_9"};
    std::vector<double> times[5];
    for (int round = -1; round < rounds; ++round) {
        for (int position = 0; position < 5; ++position) {
            int arm = (position + round + 5) % 5;
            Times t{};
            if (arm < 2) {
                const auto start = Clock::now();
                cpu<9>(tape, n, observed, arm == 0 ? 1 : threads);
                t.wall_ms = elapsed(start);
                compare(reference, observed.results.data(), observed.features.data());
            } else if (arm == 2) t = gpu.run<1>(reference);
            else if (arm == 3) t = gpu.run<3>(reference);
            else t = gpu.run<9>(reference);
            if (round < 0) continue;
            times[arm].push_back(t.wall_ms);
            raw << n << ',' << round + 1 << ',' << position + 1 << ',' << names[arm] << ','
                << (arm == 0 ? 1 : arm == 1 ? threads : 0) << ',' << std::fixed << std::setprecision(6)
                << t.wall_ms << ',';
            if (arm < 2) raw << ",,";
            else raw << t.upload << ',' << t.kernel << ',' << t.download;
            raw << ',' << (n * arms) << ',' << n << ",0\n";
        }
        raw.flush();
        check(raw.good(), "failed to write timing data");
    }
    for (int i = 0; i < 5; i++) {
        std::sort(times[i].begin(), times[i].end());
        std::cout << "paths=" << n << " method=" << names[i] << " median_ms=" << times[i][rounds / 2]
                  << " differences=0\n";
    }
    std::cout.flush();
}

int main(int argc, char** argv) try {
    check(argc == 4 || argc == 5, "scenario_bench quotes.csv output-prefix threads [smoke]");
    auto tape = load_tape(argv[1]);
    int threads = std::stoi(argv[3]);
    check(threads >= 1 && threads <= 64, "bad thread count");
    omp_set_dynamic(0);
    int actual = 0;
#pragma omp parallel num_threads(threads)
    {
#pragma omp single
        actual = omp_get_num_threads();
    }
    check(actual == threads, "OpenMP worker count mismatch");
    cudaDeviceProp prop{};
    checked(cudaGetDeviceProperties(&prop, 0));
    int runtime = 0;
    checked(cudaRuntimeGetVersion(&runtime));
    std::cout << "device=" << prop.name << " sm=" << prop.major << prop.minor << " runtime=" << runtime
              << " omp_threads=" << actual << " events=" << tape.size() << '\n';
    resources<1>(prop);
    resources<3>(prop);
    resources<9>(prop);
    std::string prefix(argv[2]);
    std::ofstream raw(prefix + "-timings.csv");
    check(raw.good(), "cannot open timing file");
    raw << "paths,round,position,method,cpu_threads,wall_ms,h2d_ms,kernel_ms,d2h_ms,"
           "results_checked,features_checked,differences\n";
    if (argc == 5) {
        check(std::string(argv[4]) == "smoke", "expected smoke");
        benchmark(tape, prefix, 257, threads, 1, raw, false);
    } else {
        for (u32 paths : {4096u, 32768u, 131072u})
            benchmark(tape, prefix, paths, threads, 5, raw, paths == 131072);
    }
} catch (const std::exception& error) {
    std::cerr << error.what() << '\n';
    return 1;
}
