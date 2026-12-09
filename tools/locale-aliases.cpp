// Unicode locale identifier aliases from ICU4C 79.1.
#include <unicode/ures.h>
#include <unicode/unistr.h>
#include <unicode/uloc.h>
#include <iostream>
#include <memory>
using namespace std;
using Bundle = unique_ptr<UResourceBundle, decltype(&ures_close)>;

int main() {
  UErrorCode status = U_ZERO_ERROR;
  for (string table : {"language", "script", "territory", "subdivision", "variant", "tz"}) {
    bool zone = table == "tz";
    Bundle root(ures_openDirect(nullptr, zone ? "keyTypeData" : "metadata", &status), ures_close);
    Bundle aliases(ures_getByKey(root.get(), zone ? "bcpTypeAlias" : "alias", nullptr, &status), ures_close);
    Bundle list(ures_getByKey(aliases.get(), table.c_str(), nullptr, &status), ures_close);
    if (U_FAILURE(status)) return 1;
    for (int i = 0; i < ures_getSize(list.get()); i++) {
      Bundle item(ures_getByIndex(list.get(), i, nullptr, &status), ures_close);
      int32_t length;
      auto chars = zone ? ures_getString(item.get(), &length, &status)
                        : ures_getStringByKey(item.get(), "replacement", &length, &status);
      if (U_FAILURE(status)) return 1;
      string replacement;
      icu::UnicodeString(chars, length).toUTF8String(replacement);
      cout << table << "\t" << ures_getKey(item.get()) << "\t" << replacement << "\n";
    }
  }
}
