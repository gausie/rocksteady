// Generate primary ordering for individual emoji from ICU4C 79.1.
#include <unicode/ucol.h>
#include <unicode/unistr.h>
#include <unicode/uchar.h>
#include <algorithm>
#include <iostream>
#include <vector>
int main() {
  UErrorCode status = U_ZERO_ERROR;
  auto collator = ucol_open("und@collation=emoji", &status);
  if (U_FAILURE(status)) return 1;
  std::vector<icu::UnicodeString> symbols;
  for (UChar32 c = 128; c <= 0x10ffff; ++c)
    if (u_hasBinaryProperty(c, UCHAR_EMOJI)) symbols.emplace_back(c);
  std::stable_sort(symbols.begin(), symbols.end(), [&](auto &a, auto &b) {
    return ucol_strcoll(collator, a.getBuffer(), a.length(), b.getBuffer(),
                        b.length()) == UCOL_LESS;
  });
  ucol_close(collator);
  std::string data;
  for (auto &symbol : symbols) {
    data += "<";
    symbol.toUTF8String(data);
  }
  std::cout << data << "\n";
}
