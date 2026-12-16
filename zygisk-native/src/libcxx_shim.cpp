// Vendored libc++ (n30) headers call std::__ndk1::__hash_memory, which NDK r29's
// libc++_static.a does not define. Same FNV shim used by tools/build_lsplant.ps1.
#include <cstddef>
#include <cstdint>

namespace std {
inline namespace __ndk1 {
size_t __hash_memory(const void* p, size_t n) noexcept {
    const unsigned char* b = static_cast<const unsigned char*>(p);
    uint64_t h = 1469598103934665603ULL;
    for (size_t i = 0; i < n; ++i) {
        h ^= b[i];
        h *= 1099511628211ULL;
    }
    h ^= static_cast<uint64_t>(n);
    return static_cast<size_t>(h);
}
}  // namespace __ndk1
}  // namespace std
