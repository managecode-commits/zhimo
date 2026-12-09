// Copyright © 2026 立方田 <managecode@gmail.com>
#pragma once
#include <string_view>

namespace zhimo {
constexpr bool UseNativeCase(bool caps_lock, bool shift, bool letter) {
  return caps_lock || (shift && letter);
}
// Win32 virtual-key values. Literal keys are forwarded to the host so its
// keyboard layout (including shifted symbols and dead keys) remains authoritative.
constexpr bool IsLiteralBoundaryKey(unsigned key) {
  return (key >= 0x30 && key <= 0x39) || (key >= 0x60 && key <= 0x6f) ||
         (key >= 0xba && key <= 0xc0) || (key >= 0xdb && key <= 0xdf) || key == 0xe2;
}
constexpr bool EqualAsciiInsensitive(std::wstring_view first, std::wstring_view second) {
  if (first.size() != second.size()) return false;
  for (size_t i = 0; i < first.size(); ++i) {
    const auto lower = [](wchar_t c) { return c >= L'A' && c <= L'Z' ? c + (L'a' - L'A') : c; };
    if (lower(first[i]) != lower(second[i])) return false;
  }
  return true;
}
constexpr bool IsEmEditorDocument(std::wstring_view executable, std::wstring_view window_class,
                                  bool same_process, bool related_to_context, bool password) {
  return same_process && related_to_context && !password &&
      EqualAsciiInsensitive(executable, L"EmEditor.exe") &&
      EqualAsciiInsensitive(window_class, L"EmEditorView");
}
// Stable Windows InputScope wire values, kept independent of Windows headers so
// privacy precedence can be regression-tested on every CI host.
constexpr unsigned MergeInputScope(unsigned current, int scope) {
  if (current == 1 || scope == 31 || (scope >= 63 && scope <= 66)) return 1;
  if (current == 5 || scope == 61) return 5;
  if (scope == 5) return 2;  // IS_EMAIL_SMTPEMAILADDRESS
  if (scope == 1) return 3;  // IS_URL
  return current;
}

// Maps US-layout virtual keys + Shift state to Chinese full-width punctuation.
// Returns nullptr when key is not mapped or when a decimal/colon follows a digit.
inline const wchar_t* MapChinesePunctuationKey(unsigned key, bool shift, bool after_digit,
                                               bool& double_quote_open,
                                               bool& single_quote_open) {
  if (after_digit && ((key == 0xbe && !shift) || (key == 0xba && shift))) return nullptr;
  if (key == 0xde) {  // VK_OEM_7 (' / ")
    if (shift) {
      double_quote_open = !double_quote_open;
      return double_quote_open ? L"\u201c" : L"\u201d";
    }
    single_quote_open = !single_quote_open;
    return single_quote_open ? L"\u2018" : L"\u2019";
  }
  if (!shift) {
    switch (key) {
      case 0xbc: return L"\uff0c";  // , -> ，
      case 0xbe: return L"\u3002";  // . -> 。
      case 0xba: return L"\uff1b";  // ; -> ；
      case 0xdb: return L"\u3010";  // [ -> 【
      case 0xdd: return L"\u3011";  // ] -> 】
      case 0xdc: return L"\u3001";  // \ -> 、
      default: return nullptr;
    }
  }
  switch (key) {
    case '1': return L"\uff01";  // ! -> ！
    case '4': return L"\uffe5";  // $ -> ￥
    case '6': return L"\u2026\u2026";  // ^ -> ……
    case '9': return L"\uff08";  // ( -> （
    case '0': return L"\uff09";  // ) -> ）
    case 0xbd: return L"\u2014\u2014";  // _ -> ——
    case 0xba: return L"\uff1a";  // : -> ：
    case 0xbc: return L"\u300a";  // < -> 《
    case 0xbe: return L"\u300b";  // > -> 》
    case 0xbf: return L"\uff1f";  // ? -> ？
    case 0xc0: return L"\uff5e";  // ~ -> ～
    default: return nullptr;
  }
}
}  // namespace zhimo
