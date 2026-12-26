// libart.so 符号解析。
//
// 事实依据（本机 SM-S9180 / Android 16 实测，脚本 _scratch/elf_probe.py）：
//   /apex/com.android.art/lib64/libart.so
//     .dynsym        2639 个符号
//     .gnu_debugdata 303576 字节（XZ 压缩的迷你 ELF，内含 .symtab 15683 个符号）
//   → ART 的内部符号只存在于 .gnu_debugdata 里，所以解析器必须能解 XZ。

#include "elf_symbols.h"

#include <dlfcn.h>
#include <elf.h>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <cstring>
#include <mutex>
#include <string>
#include <unordered_map>
#include <utility>
#include <vector>

#include "log.h"

extern "C" {
#include "xz.h"
}

namespace bilinp {
namespace {

struct SymbolCache {
    uintptr_t base = 0;
    std::string path;
    std::unordered_map<std::string, uint64_t> exact;
    std::vector<std::pair<std::string, uint64_t>> all;
    bool ready = false;
};

SymbolCache g_cache;
std::mutex g_mutex;

const char *section_name(const uint8_t *file, const Elf64_Shdr &shstr, size_t index) {
    const auto *sh = reinterpret_cast<const Elf64_Shdr *>(file + shstr.sh_offset);
    return reinterpret_cast<const char *>(file + sh[index].sh_name + shstr.sh_offset);
}

bool section_table(const uint8_t *file, const Elf64_Ehdr &eh, size_t size, const Elf64_Shdr **out) {
    if (eh.e_shoff == 0 || eh.e_shentsize != sizeof(Elf64_Shdr) || eh.e_shnum == 0 ||
        eh.e_shstrndx >= eh.e_shnum || eh.e_shoff > size) return false;
    if (static_cast<size_t>(eh.e_shnum) > (size - static_cast<size_t>(eh.e_shoff)) / sizeof(Elf64_Shdr)) {
        return false;
    }
    *out = reinterpret_cast<const Elf64_Shdr *>(file + eh.e_shoff);
    return true;
}

void collect_symbols(const uint8_t *file, size_t size, const Elf64_Ehdr &eh, SymbolCache &cache) {
    const Elf64_Shdr *sh = nullptr;
    if (!section_table(file, eh, size, &sh)) return;
    const Elf64_Shdr &shstr = sh[eh.e_shstrndx];

    for (int pass = 0; pass < 2; ++pass) {
        const uint32_t wanted = pass == 0 ? SHT_DYNSYM : SHT_SYMTAB;
        for (size_t i = 0; i < eh.e_shnum; ++i) {
            if (sh[i].sh_type != wanted || sh[i].sh_entsize != sizeof(Elf64_Sym)) continue;
            if (sh[i].sh_link >= eh.e_shnum) continue;
            const Elf64_Shdr &str = sh[sh[i].sh_link];
            if (sh[i].sh_offset > size || sh[i].sh_size > size - sh[i].sh_offset ||
                str.sh_offset > size || str.sh_size > size - str.sh_offset) continue;
            const auto *syms = reinterpret_cast<const Elf64_Sym *>(file + sh[i].sh_offset);
            const char *strs = reinterpret_cast<const char *>(file + str.sh_offset);
            const size_t count = sh[i].sh_size / sizeof(Elf64_Sym);
            for (size_t k = 1; k < count; ++k) {
                const Elf64_Sym &sym = syms[k];
                if (sym.st_name == 0 || sym.st_name >= str.sh_size) continue;
                if (sym.st_shndx == SHN_UNDEF) continue;
                const char *name = strs + sym.st_name;
                const size_t remain = static_cast<size_t>(str.sh_size - sym.st_name);
                if (memchr(name, '\0', remain) == nullptr || name[0] == '\0') continue;
                // symtab（第二遍）补全 dynsym 没有的内部符号，不覆盖已解析项。
                if (cache.exact.emplace(name, sym.st_value).second) {
                    cache.all.emplace_back(name, sym.st_value);
                }
            }
        }
    }
    (void)section_name;
}

std::vector<uint8_t> decompress_xz(const uint8_t *in, size_t len, bool *ok) {
    *ok = false;
    // xz-embedded 的 CRC 表必须显式初始化，否则流头 CRC 校验失败 → XZ_DATA_ERROR(7)。
    static std::once_flag crc_once;
    std::call_once(crc_once, [] {
        xz_crc32_init();
#ifdef XZ_USE_CRC64
        xz_crc64_init();
#endif
    });
    // .gnu_debugdata 解压后通常 1~3MB；给 64MB 上限，超了直接放弃。
    constexpr size_t kMaxOut = 64u * 1024 * 1024;
    std::vector<uint8_t> out;
    size_t cap = 4u * 1024 * 1024;
    while (cap <= kMaxOut) {
        out.assign(cap, 0);
        xz_dec *dec = xz_dec_init(XZ_SINGLE, 0);
        if (dec == nullptr) return {};
        xz_buf buf{};
        buf.in = in;
        buf.in_pos = 0;
        buf.in_size = len;
        buf.out = out.data();
        buf.out_pos = 0;
        buf.out_size = cap;
        const xz_ret ret = xz_dec_run(dec, &buf);
        const size_t produced = buf.out_pos;
        xz_dec_end(dec);
        if (ret == XZ_STREAM_END) {
            out.resize(produced);
            *ok = true;
            return out;
        }
        if (ret != XZ_BUF_ERROR) {
            if (len >= 6) {
                LOGE("xz: decode failed ret=%d in_pos=%zu out_pos=%zu in=%zu first=%02x%02x%02x%02x%02x%02x",
                     static_cast<int>(ret), buf.in_pos, buf.out_pos, len, in[0], in[1], in[2], in[3],
                     in[4], in[5]);
            } else {
                LOGE("xz: decode failed ret=%d in_pos=%zu out_pos=%zu in=%zu",
                     static_cast<int>(ret), buf.in_pos, buf.out_pos, len);
            }
            return {};
        }
        cap *= 2;
    }
    return {};
}

bool parse_maps_line(const char *line, std::string *path, uintptr_t *base) {
    char *match = const_cast<char *>(strstr(line, "libart.so"));
    if (match == nullptr) return false;
    char *end_path = match + strlen("libart.so");
    for (char *p = end_path; *p != '\0' && *p != '\n'; ++p) {
        if (*p == ' ') {
            *p = '\0';
            break;
        }
    }
    // 路径从**字段起点**开始，不是从 "libart.so" 匹配点：
    // maps 行是「地址区间 权限 偏移 dev inode 路径」，匹配点只覆盖文件名。
    size_t start_index = static_cast<size_t>(match - line);
    // 往回走到这个字段的起点：遇到空白就停（不是"跳过空白"——路径本身就是一个 token）。
    while (start_index > 0 && line[start_index - 1] != ' ' && line[start_index - 1] != '\t' &&
           line[start_index - 1] != '\n') {
        --start_index;
    }
    size_t end_index = static_cast<size_t>(end_path - line);
    unsigned long start_addr = 0;
    unsigned long offset = 0;
    if (sscanf(line, "%lx-%*lx %*s %lx", &start_addr, &offset) != 2) return false;
    *base = static_cast<uintptr_t>(start_addr) - static_cast<uintptr_t>(offset);
    *path = std::string(line + start_index, end_index - start_index);
    return true;
}

bool locate_libart(std::string &path, uintptr_t &base) {
    FILE *fp = fopen("/proc/self/maps", "re");
    if (fp == nullptr) return false;
    char line[1024];
    bool found = false;
    while (fgets(line, sizeof(line), fp) != nullptr) {
        std::string candidate_path;
        uintptr_t candidate_base = 0;
        if (!parse_maps_line(line, &candidate_path, &candidate_base)) continue;
        if (found) continue;  // 取第一个（最低地址）映射即可
        path = candidate_path;
        base = candidate_base;
        found = true;
    }
    fclose(fp);
    return found;
}

bool build_cache(std::string *err, const char *forced_path = nullptr, uintptr_t forced_base = 0) {
    std::string path;
    uintptr_t base = 0;
    if (forced_path != nullptr) {
        path = forced_path;
        base = forced_base;
    } else if (!locate_libart(path, base)) {
        if (err) *err = "libart.so not found in /proc/self/maps";
        return false;
    }
    const int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        if (err) *err = "open " + path + " failed";
        return false;
    }
    struct stat st{};
    if (fstat(fd, &st) != 0 || st.st_size <= 0) {
        close(fd);
        if (err) *err = "fstat failed";
        return false;
    }
    const size_t size = static_cast<size_t>(st.st_size);
    void *map = mmap(nullptr, size, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (map == MAP_FAILED) {
        if (err) *err = "mmap libart failed";
        return false;
    }
    const auto *file = static_cast<const uint8_t *>(map);
    SymbolCache cache;
    cache.base = base;
    cache.path = path;
    memcpy(&cache.base, &base, sizeof(base));

    if (size > sizeof(Elf64_Ehdr) && memcmp(file, ELFMAG, SELFMAG) == 0 && file[EI_CLASS] == ELFCLASS64) {
        Elf64_Ehdr eh{};
        memcpy(&eh, file, sizeof(eh));
        collect_symbols(file, size, eh, cache);

        // .dynsym 里查不到的内部符号在 .gnu_debugdata 里。
        const Elf64_Shdr *sh = nullptr;
        if (section_table(file, eh, size, &sh)) {
            const Elf64_Shdr &shstr = sh[eh.e_shstrndx];
            if (shstr.sh_offset <= size && shstr.sh_size <= size - shstr.sh_offset) {
                for (size_t i = 0; i < eh.e_shnum; ++i) {
                    if (sh[i].sh_type != SHT_PROGBITS || sh[i].sh_name >= shstr.sh_size) continue;
                    const char *name = reinterpret_cast<const char *>(file + shstr.sh_offset + sh[i].sh_name);
                    const size_t remain = static_cast<size_t>(shstr.sh_size - sh[i].sh_name);
                    if (memchr(name, '\0', remain) == nullptr) continue;
                    if (strcmp(name, ".gnu_debugdata") != 0) continue;
                    if (sh[i].sh_offset > size || sh[i].sh_size > size - sh[i].sh_offset) break;
                    LOGI("debugdata: section found, size=%zu", static_cast<size_t>(sh[i].sh_size));
                    bool ok = false;
                    std::vector<uint8_t> mini =
                        decompress_xz(file + sh[i].sh_offset, sh[i].sh_size, &ok);
                    LOGI("debugdata: decompressed=%zu ok=%d", mini.size(), ok ? 1 : 0);
                    if (!ok || mini.size() <= sizeof(Elf64_Ehdr)) break;
                    if (memcmp(mini.data(), ELFMAG, SELFMAG) != 0 || mini[EI_CLASS] != ELFCLASS64) break;
                    Elf64_Ehdr mini_eh{};
                    memcpy(&mini_eh, mini.data(), sizeof(mini_eh));
                    collect_symbols(mini.data(), mini.size(), mini_eh, cache);
                    LOGI("debugdata: parsed, total symbols=%zu", cache.exact.size());
                    break;
                }
            }
        }
    }
    munmap(map, size);

    if (cache.exact.empty()) {
        if (err) *err = "no symbols parsed from " + path;
        return false;
    }
    LOGI("art symbols: %zu names, base=%#lx, file=%s", cache.exact.size(),
         static_cast<unsigned long>(cache.base), path.c_str());
    g_cache = std::move(cache);
    g_cache.ready = true;
    return true;
}

}  // namespace

bool prepare_art_symbols(std::string *err) {
    std::lock_guard<std::mutex> guard(g_mutex);
    if (g_cache.ready) return true;
    return build_cache(err);
}

bool locate_from_line(const char *line, std::string *path, uintptr_t *base) {
    if (line == nullptr || path == nullptr || base == nullptr) return false;
    return parse_maps_line(line, path, base);
}

bool parse_symbol_file(const char *path, uintptr_t base, std::string *err) {
    std::lock_guard<std::mutex> guard(g_mutex);
    g_cache.ready = false;
    return build_cache(err, path, base);
}

size_t symbol_count() { return g_cache.exact.size(); }

void *resolve_art_symbol(std::string_view name, bool prefix) {
    {
        std::lock_guard<std::mutex> guard(g_mutex);
        if (!g_cache.ready) {
            std::string err;
            if (!build_cache(&err)) {
                LOGE("art symbol cache unavailable: %s", err.c_str());
                return nullptr;
            }
        }
    }
    const std::string key(name);

    // Android 16 兼容别名：A16 删掉了 JitCodeCache::GarbageCollectCache，实际收集入口
    // 是 DoCollection（签名一致：(JitCodeCache*, Thread*)）。LSPlant 6.0 只认前者，
    // 找不到就 Init 失败；这里把它映射到后者，等于让 JIT 保护钩子挂到真正会跑的函数上。
    static constexpr std::string_view kLegacyJitGc =
        "_ZN3art3jit12JitCodeCache19GarbageCollectCacheEPNS_6ThreadE";
    static constexpr std::string_view kModernJitGc =
        "_ZN3art3jit12JitCodeCache12DoCollectionEPNS_6ThreadE";
    if (!prefix && name == kLegacyJitGc) {
        auto alias = g_cache.exact.find(std::string(kModernJitGc));
        if (alias != g_cache.exact.end()) {
            LOGI("art symbol alias: GarbageCollectCache -> DoCollection");
            return reinterpret_cast<void *>(g_cache.base + alias->second);
        }
    }

    if (!prefix) {
        auto it = g_cache.exact.find(key);
        if (it != g_cache.exact.end()) {
            return reinterpret_cast<void *>(g_cache.base + it->second);
        }
        return dlsym(RTLD_DEFAULT, key.c_str());
    }
    for (const auto &entry : g_cache.all) {
        if (entry.first.size() >= key.size() && entry.first.compare(0, key.size(), key) == 0) {
            return reinterpret_cast<void *>(g_cache.base + entry.second);
        }
    }
    return nullptr;
}

}  // namespace bilinp