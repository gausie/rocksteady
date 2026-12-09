// Localized names of the engine's calendars, ICU4C 79.1.
#include <unicode/uldnames.h>
#include <unicode/uloc.h>
#include <unicode/unistr.h>
#include <iostream>
#include <set>
#include <string>
using namespace std;

int main() {
  set<string> languages;
  for (int i = 0; i < uloc_countAvailable(); ++i) {
    string id = uloc_getAvailable(i);
    languages.insert(id.substr(0, id.find('_')));
  }
  for (auto &lang : languages) {
    UErrorCode status = U_ZERO_ERROR;
    UDisplayContext context = UDISPCTX_NO_SUBSTITUTE;
    auto names = uldn_openForContext(lang.c_str(), &context, 1, &status);
    if (U_FAILURE(status)) return 1;
    for (auto id : {"iso8601", "gregory", "japanese", "roc", "buddhist", "ethiopic",
                    "ethioaa", "coptic", "indian", "persian", "islamic-civil",
                    "islamic-tbla", "islamic-umalqura", "chinese", "dangi", "hebrew"}) {
      UChar buf[512];
      status = U_ZERO_ERROR;
      auto key = uloc_toLegacyType("calendar", id);
      int n = uldn_keyValueDisplayName(names, "calendar", key, buf, 512, &status);
      if (n <= 0 || status == U_MISSING_RESOURCE_ERROR) continue;
      if (U_FAILURE(status)) return 1;
      string value;
      icu::UnicodeString(buf, n).toUTF8String(value);
      cout << lang << ":" << id << "\t" << value << "\n";
    }
    uldn_close(names);
  }
}
