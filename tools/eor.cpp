// Extract the Latin tailoring of the ICU4C 79.1 European ordering rules.
#include <unicode/ucol.h>
#include <unicode/unistr.h>
#include <iostream>
int main() {
  UErrorCode status = U_ZERO_ERROR;
  auto collator = ucol_open("de@collation=eor", &status);
  if (U_FAILURE(status)) return 1;
  int32_t n;
  auto rules = ucol_getRules(collator, &n);
  std::string text;
  icu::UnicodeString(rules, n).toUTF8String(text);
  ucol_close(collator);
  auto end = text.find("&[last tertiary ignorable]");
  if (end == std::string::npos) return 1;
  std::cout << text.substr(0, end) << "\n";
}
