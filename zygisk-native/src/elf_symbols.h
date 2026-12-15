#pragma once

#include <cstdint>
#include <string_view>

namespace bilinp {

// 解析 libart.so 的符号（.dynsym 优先，缺失时解 .gnu_debugdata 里的 .symtab）。
// 返回运行时绝对地址；找不到返回 nullptr。
//   exact = false : 前缀匹配（LSPlant 的 art_symbol_prefix_resolver 用它找内部符号）
void *resolve_art_symbol(std::string_view name, bool prefix);

// 预加载符号表（首次解析约 10~30ms，之后 O(1)/O(n) 内存查）。
// 返回 false 表示 libart 定位或解析失败（错误原因写 err）。
bool prepare_art_symbols(std::string *err);

// 自测入口（selftest.cpp 用）：直接解析指定 ELF 文件，base 作为加载基址。
// 真机验证用：把 /apex/.../libart.so 传进来，看能否解析出符号、地址是否合理。
bool parse_symbol_file(const char *path, uintptr_t base, std::string *err);
size_t symbol_count();

// 从一行 /proc/self/maps 里取 (path, base)，自测用。
bool locate_from_line(const char *line, std::string *path, uintptr_t *base);

}  // namespace bilinp