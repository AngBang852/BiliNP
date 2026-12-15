// 真机自测：验证 libart 符号解析（.dynsym + .gnu_debugdata）。
//
//   adb push bilinp_symbol_selftest /data/local/tmp/
//   adb shell /data/local/tmp/bilinp_symbol_selftest /apex/com.android.art/lib64/libart.so 0
//
// 期望：symbols ≈ 15683（本机 Android 16 实测值），并打印几个 ART 内部符号的地址。

#include <cstdio>
#include <cstdlib>
#include <string>

#include "elf_symbols.h"

int main(int argc, char **argv) {
    if (argc >= 3 && std::strcmp(argv[1], "--maps-file") == 0) {
        FILE *fp = std::fopen(argv[2], "re");
        if (fp == nullptr) {
            std::printf("cannot open %s\n", argv[2]);
            return 1;
        }
        char line[1024];
        if (std::fgets(line, sizeof(line), fp) == nullptr) {
            std::fclose(fp);
            std::printf("empty file\n");
            return 1;
        }
        std::fclose(fp);
        std::string path;
        unsigned long base = 0;
        const bool ok = bilinp::locate_from_line(line, &path,
                                                 reinterpret_cast<uintptr_t *>(&base));
        std::printf("maps-line parse: %s path=%s base=%#lx\n", ok ? "OK" : "FAIL",
                    ok ? path.c_str() : "-", base);
        return ok ? 0 : 1;
    }
    if (argc >= 3 && std::strcmp(argv[1], "--maps") == 0) {
        std::string path;
        unsigned long base = 0;
        const bool ok = bilinp::locate_from_line(argv[2], &path,
                                                 reinterpret_cast<uintptr_t *>(&base));
        std::printf("maps-line parse: %s path=%s base=%#lx\n", ok ? "OK" : "FAIL",
                    ok ? path.c_str() : "-", base);
        return ok ? 0 : 1;
    }
    const char *path = argc > 1 ? argv[1] : "/apex/com.android.art/lib64/libart.so";
    const unsigned long base = argc > 2 ? strtoul(argv[2], nullptr, 0) : 0;
    std::string err;
    const bool ok = bilinp::parse_symbol_file(path, base, &err);
    std::printf("parse %s base=%#lx -> %s, symbols=%zu\n", path, base, ok ? "OK" : "FAIL",
                bilinp::symbol_count());
    if (!ok) {
        std::printf("error: %s\n", err.c_str());
        return 1;
    }
    const char *probes[] = {
        "_ZN3art9ArtMethod17GetQuickFrameInfoEv",
        "_ZN3art9ArtMethod15SetNotIntrinsicEv",
        "_ZN3art12PrettyMethodEPNS_9ArtMethodEb",
        "_ZN3art15instrumentation15Instrumentation25DeoptimizeAllThreadFramesEv",
    };
    for (const char *name : probes) {
        std::printf("  exact  %-70s -> %p\n", name, bilinp::resolve_art_symbol(name, false));
    }
    std::printf("  prefix %-70s -> %p\n", "_ZN3art9ArtMethod",
                bilinp::resolve_art_symbol("_ZN3art9ArtMethod", true));
    return 0;
}