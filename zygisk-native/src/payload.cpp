// 载荷：模块 APK 的发布与内存 DEX 装载。
//
// 装载约束：
//   1. pre 阶段（zygote 权限）只能拿 fd；post 阶段（app 沙箱）才能写文件。
//   2. dex 不落盘：post 阶段从副本里读字节 → InMemoryDexClassLoader。

#include "payload.h"

#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>
#include <zlib.h>

#include <algorithm>
#include <cstring>

#include "log.h"

namespace bilinp::payload {
namespace {

constexpr uint32_t kEocdSig = 0x06054b50;
constexpr uint32_t kCentralSig = 0x02014b50;
constexpr uint32_t kLocalSig = 0x04034b50;
constexpr off_t kMaxApk = 256LL * 1024 * 1024;
constexpr size_t kMaxDexBytes = 64u * 1024 * 1024;
constexpr int kMaxDexCount = 32;

uint16_t rd16(const uint8_t *p) { return static_cast<uint16_t>(p[0] | (p[1] << 8)); }
uint32_t rd32(const uint8_t *p) {
    return static_cast<uint32_t>(p[0]) | (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) | (static_cast<uint32_t>(p[3]) << 24);
}

bool read_exact(int fd, void *buf, size_t len, off_t off) {
    auto *p = static_cast<uint8_t *>(buf);
    size_t done = 0;
    while (done < len) {
        const ssize_t n = pread(fd, p + done, len - done, off + static_cast<off_t>(done));
        if (n <= 0) return false;
        done += static_cast<size_t>(n);
    }
    return true;
}

bool inflate_raw(const uint8_t *in, size_t in_size, std::vector<uint8_t> *out, size_t expect) {
    if (expect == 0 || expect > kMaxDexBytes || in_size > static_cast<size_t>(kMaxApk)) return false;
    out->assign(expect, 0);
    z_stream z{};
    if (inflateInit2(&z, -MAX_WBITS) != Z_OK) return false;
    z.next_in = const_cast<Bytef *>(in);
    z.avail_in = static_cast<uInt>(in_size);
    z.next_out = out->data();
    z.avail_out = static_cast<uInt>(out->size());
    const int ret = inflate(&z, Z_FINISH);
    const size_t produced = out->size() - z.avail_out;
    inflateEnd(&z);
    if (ret != Z_STREAM_END || produced != expect) {
        LOGE("inflate failed ret=%d produced=%zu expect=%zu", ret, produced, expect);
        return false;
    }
    out->resize(produced);
    return true;
}

// 内容指纹：size + 头 64KB + 尾 64KB 的 FNV-1a。够区分不同构建，
// 又不用为 20MB 文件算完整 SHA-256（每个子进程都要跑一次）。
uint64_t fingerprint(int fd, size_t total) {
    constexpr size_t kChunk = 64 * 1024;
    uint64_t hash = 1469598103934665603ULL;
    auto mix = [&hash](const uint8_t *p, size_t n) {
        for (size_t i = 0; i < n; ++i) {
            hash ^= p[i];
            hash *= 1099511628211ULL;
        }
    };
    hash ^= total;
    hash *= 1099511628211ULL;
    std::vector<uint8_t> buf(std::min(kChunk, total));
    if (read_exact(fd, buf.data(), buf.size(), 0)) mix(buf.data(), buf.size());
    if (total > kChunk * 2) {
        if (read_exact(fd, buf.data(), buf.size(), static_cast<off_t>(total - buf.size()))) {
            mix(buf.data(), buf.size());
        }
    }
    return hash;
}

bool is_dex_name(const char *name, size_t len) {    // classes.dex / classes2.dex ... classes9.dex
    if (len < 11 || len > 13) return false;
    if (memcmp(name, "classes", 7) != 0) return false;
    if (memcmp(name + len - 4, ".dex", 4) != 0) return false;
    for (size_t i = 7; i + 4 < len; ++i) {
        if (name[i] < '0' || name[i] > '9') return false;
    }
    return true;
}

// 从 zip 里按名字取 dex（支持 stored / deflate 两种压缩方式）。
bool extract_dex(int fd, off_t cd_offset, size_t cd_size, std::vector<std::vector<uint8_t>> *out,
                 std::string *err) {
    std::vector<uint8_t> cd(cd_size);
    if (!read_exact(fd, cd.data(), cd.size(), cd_offset)) {
        *err = "read central directory failed";
        return false;
    }
    size_t pos = 0;
    int found = 0;
    while (pos + 46 <= cd.size()) {
        const uint8_t *e = cd.data() + pos;
        if (rd32(e) != kCentralSig) break;
        const uint16_t method = rd16(e + 10);
        const uint32_t comp_size = rd32(e + 20);
        const uint32_t uncomp_size = rd32(e + 24);
        const uint16_t name_len = rd16(e + 28);
        const uint16_t extra_len = rd16(e + 30);
        const uint16_t comment_len = rd16(e + 32);
        const uint32_t local_offset = rd32(e + 42);
        if (pos + 46 + name_len > cd.size()) break;
        const size_t record_len = 46u + static_cast<size_t>(name_len) +
                                  static_cast<size_t>(extra_len) + static_cast<size_t>(comment_len);
        if (record_len > cd.size() - pos) break;
        const char *name = reinterpret_cast<const char *>(e + 46);
        if (is_dex_name(name, name_len)) {
            if (found >= kMaxDexCount) {
                *err = "too many dex entries";
                return false;
            }
            if (comp_size == 0 || static_cast<uint64_t>(comp_size) > static_cast<uint64_t>(kMaxApk) ||
                uncomp_size == 0 || uncomp_size > kMaxDexBytes ||
                (method == 0 && comp_size != uncomp_size)) {
                *err = "dex entry exceeds size limits";
                return false;
            }
            uint8_t local[30];
            if (!read_exact(fd, local, sizeof(local), static_cast<off_t>(local_offset)) ||
                rd32(local) != kLocalSig) {
                *err = "bad local header";
                return false;
            }
            const uint16_t l_name = rd16(local + 26);
            const uint16_t l_extra = rd16(local + 28);
            const off_t data_off = static_cast<off_t>(local_offset) + 30 + l_name + l_extra;
            std::vector<uint8_t> raw(comp_size);
            if (!read_exact(fd, raw.data(), raw.size(), data_off)) {
                *err = "read dex payload failed";
                return false;
            }
            std::vector<uint8_t> dex;
            if (method == 0) {
                dex = std::move(raw);
            } else if (method == 8) {
                if (!inflate_raw(raw.data(), raw.size(), &dex, uncomp_size)) {
                    *err = "inflate dex failed";
                    return false;
                }
            } else {
                LOGE("unsupported zip method %u for %.*s", method, static_cast<int>(name_len), name);
            }
            if (!dex.empty()) {
                LOGI("payload: dex %.*s %zu bytes", static_cast<int>(name_len), name, dex.size());
                out->push_back(std::move(dex));
                ++found;
            }
        }
        pos += record_len;
    }
    if (found == 0) *err = "no classes*.dex in module apk";
    return found > 0;
}

}  // namespace

bool publish(int apk_fd, const std::string &data_dir, Published *out, std::string *err) {
    // apk_fd 是 preAppSpecialize（zygote 权限）阶段打开的模块 APK：post 阶段已降权，
    // 再去 openat 模块目录会 EACCES，只能复用这个已打开的 fd。
    if (apk_fd < 0) {
        *err = "apk fd invalid";
        return false;
    }
    struct stat st{};
    if (fstat(apk_fd, &st) != 0 || st.st_size <= 0 || st.st_size > kMaxApk) {
        *err = "bad module.apk size";
        return false;
    }
    const size_t total = static_cast<size_t>(st.st_size);

    // 落盘：宿主自己的 files 目录。
    //
    // ★ 2026-12-14 真机事故（必须记住）：原来用「文件大小相同就复用」做去重，
    //   而两次构建的 APK **恰好都是 26775957 字节** ⇒ 新版永远复用旧副本，
    //   宿主一直加载几天前的 dex，表现为「刷了新模块但完全没变化」。
    //   现在改成**内容寻址**：文件名带 header/tail/size 的哈希，内容变了必然换文件。
    const std::string dir = data_dir + "/files/bilipnp";
    mkdir((data_dir + "/files").c_str(), 0700);
    mkdir(dir.c_str(), 0700);

    char hash_buf[20];
    snprintf(hash_buf, sizeof(hash_buf), "%016llx",
             static_cast<unsigned long long>(fingerprint(apk_fd, total)));
    const std::string final_path = dir + "/module-" + hash_buf + ".apk";
    struct stat existing{};
    const bool reusable = stat(final_path.c_str(), &existing) == 0 &&
                          static_cast<size_t>(existing.st_size) == total;
    if (!reusable) {
        const std::string tmp = dir + "/.bootstrap-" + std::to_string(getpid()) + ".tmp";
        const int dst = open(tmp.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
        if (dst < 0) {
            *err = "create apk copy failed";
            return false;
        }
        std::vector<uint8_t> chunk(64 * 1024);
        size_t off = 0;
        while (off < total) {
            const size_t want = std::min(chunk.size(), total - off);
            if (!read_exact(apk_fd, chunk.data(), want, static_cast<off_t>(off))) {
                *err = "read module.apk failed";
                close(dst);
                return false;
            }
            size_t written = 0;
            while (written < want) {
                const ssize_t n = write(dst, chunk.data() + written, want - written);
                if (n <= 0) {
                    *err = "write apk copy failed";
                    close(dst);
                    return false;
                }
                written += static_cast<size_t>(n);
            }
            off += want;
        }
        fchmod(dst, 0400);
        fsync(dst);
        close(dst);
        if (rename(tmp.c_str(), final_path.c_str()) != 0) {
            *err = "rename apk copy failed";
            return false;
        }
        LOGI("payload: apk published %s (%zu bytes)", final_path.c_str(), total);
    } else {
        LOGI("payload: reuse apk copy %s (%zu bytes)", final_path.c_str(), total);
    }

    // 从磁盘副本解析 zip（流式 pread，不把 22MB 读进内存）。
    const int fd = open(final_path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        *err = "reopen apk copy failed";
        return false;
    }
    const off_t tail = total > 66560 ? static_cast<off_t>(total) - 66560 : 0;
    std::vector<uint8_t> tail_buf(static_cast<size_t>(total - tail));
    if (!read_exact(fd, tail_buf.data(), tail_buf.size(), tail)) {
        *err = "read eocd failed";
        close(fd);
        return false;
    }
    ssize_t eocd = -1;
    for (ssize_t i = static_cast<ssize_t>(tail_buf.size()) - 22; i >= 0; --i) {
        if (rd32(tail_buf.data() + i) == kEocdSig) {
            eocd = i;
            break;
        }
    }
    if (eocd < 0) {
        *err = "eocd not found";
        close(fd);
        return false;
    }
    const uint32_t cd_size = rd32(tail_buf.data() + eocd + 12);
    const uint32_t cd_offset = rd32(tail_buf.data() + eocd + 16);
    close(fd);
    if (cd_size == 0 || static_cast<size_t>(cd_offset) > total ||
        static_cast<size_t>(cd_size) > total - static_cast<size_t>(cd_offset)) {
        *err = "central directory outside apk";
        return false;
    }
    out->cd_offset = static_cast<off_t>(cd_offset);
    out->cd_size = cd_size;
    out->apk_path = final_path;
    return true;
}

// 仅在 PathClassLoader 不可用时调用：把 APK 里的 classes*.dex 解进内存。
bool load_dex(Published *out, std::string *err) {
    if (!out->dex.empty()) return true;
    const int fd = open(out->apk_path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        *err = "reopen apk failed";
        return false;
    }
    const bool ok = extract_dex(fd, out->cd_offset, out->cd_size, &out->dex, err);
    close(fd);
    return ok;
}

jobject make_loader(JNIEnv *env, Published &published, std::string *err) {
    jclass loader_cls = env->FindClass("java/lang/ClassLoader");
    jmethodID get_system = env->GetStaticMethodID(loader_cls, "getSystemClassLoader",
                                                  "()Ljava/lang/ClassLoader;");
    jobject parent = env->CallStaticObjectMethod(loader_cls, get_system);

    // ★ 2026-12-14 性能修复：优先用 **PathClassLoader(已落盘的 module-<hash>.apk)**。
    //   之前的 InMemoryDexClassLoader 要在每个 bili 进程里把 17 个 dex（约 38MB）
    //   解压进内存，冷启动直接多出数百毫秒 + 几十 MB 常驻 —— 实测比 LSPosed 卡明显。
    //   走文件后 ART 可以 mmap 并生成 vdex/oat，第二次启动更快，内存也降下来。
    jclass path_loader = env->FindClass("dalvik/system/PathClassLoader");
    if (path_loader != nullptr) {
        jmethodID ctor = env->GetMethodID(
            path_loader, "<init>", "(Ljava/lang/String;Ljava/lang/ClassLoader;)V");
        if (ctor != nullptr) {
            jstring path = env->NewStringUTF(published.apk_path.c_str());
            jobject loader = env->NewObject(path_loader, ctor, path, parent);
            env->DeleteLocalRef(path);
            if (env->ExceptionCheck()) {
                env->ExceptionDescribe();
                env->ExceptionClear();
            } else if (loader != nullptr) {
                LOGI("payload: PathClassLoader on %s", published.apk_path.c_str());
                env->DeleteLocalRef(path_loader);
                if (parent != nullptr) env->DeleteLocalRef(parent);
                env->DeleteLocalRef(loader_cls);
                return loader;
            }
        } else {
            env->ExceptionClear();
        }
        env->DeleteLocalRef(path_loader);
    }

    // 兜底：老路径（内存 dex）。正常设备不会走到这里。
    if (!load_dex(&published, err)) {
        if (err->empty()) *err = "dex extraction failed";
        if (parent != nullptr) env->DeleteLocalRef(parent);
        env->DeleteLocalRef(loader_cls);
        return nullptr;
    }
    jclass cls = env->FindClass("dalvik/system/InMemoryDexClassLoader");
    if (cls == nullptr) {
        env->ExceptionClear();
        *err = "InMemoryDexClassLoader not found";
        if (parent != nullptr) env->DeleteLocalRef(parent);
        env->DeleteLocalRef(loader_cls);
        return nullptr;
    }
    jclass buffer_cls = env->FindClass("java/nio/ByteBuffer");
    auto buffers = env->NewObjectArray(static_cast<jsize>(published.dex.size()), buffer_cls, nullptr);
    for (size_t i = 0; i < published.dex.size(); ++i) {
        auto &blob = published.dex[i];
        jobject buffer = env->NewDirectByteBuffer(blob.data(), static_cast<jlong>(blob.size()));
        env->SetObjectArrayElement(buffers, static_cast<jsize>(i), buffer);
        env->DeleteLocalRef(buffer);
    }
    jmethodID ctor = env->GetMethodID(cls, "<init>",
                                      "([Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V");
    jobject loader = nullptr;
    if (ctor == nullptr) {
        env->ExceptionClear();
        *err = "InMemoryDexClassLoader ctor missing";
    } else {
        loader = env->NewObject(cls, ctor, buffers, parent);
        if (env->ExceptionCheck()) {
            env->ExceptionDescribe();
            env->ExceptionClear();
            loader = nullptr;
            *err = "new InMemoryDexClassLoader failed";
        }
    }
    if (parent != nullptr) env->DeleteLocalRef(parent);
    env->DeleteLocalRef(loader_cls);
    env->DeleteLocalRef(buffers);
    env->DeleteLocalRef(buffer_cls);
    env->DeleteLocalRef(cls);
    return loader;
}

}  // namespace bilinp::payload