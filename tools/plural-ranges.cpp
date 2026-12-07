// ICU4C 79.1 plural ranges, indexed by locale and endpoint categories.
#include <unicode/ures.h>
#include <unicode/unistr.h>
#include <iostream>
#include <map>
using namespace std;
UErrorCode status=U_ZERO_ERROR;
string text(UResourceBundle* entry,int i) {
  int32_t n;
  auto str=ures_getStringByIndex(entry,i,&n,&status);
  string result;
  icu::UnicodeString(str,n).toUTF8String(result);
  return result;
}
int main(){
 auto root=ures_openDirect(nullptr,"pluralRanges",&status);
 auto locales=ures_getByKey(root,"locales",nullptr,&status);
 auto rules=ures_getByKey(root,"rules",nullptr,&status);
 if(U_FAILURE(status))return 1;
 map<string,string> groups;
 for(int i=0;i<ures_getSize(locales);++i){
   auto entry=ures_getByIndex(locales,i,nullptr,&status);
   groups[text(locales,i)]+=" "+string(ures_getKey(entry));
   ures_close(entry);
 }
 for(auto& [name,langs]:groups){
   auto group=ures_getByKey(rules,name.c_str(),nullptr,&status);
   cout<<langs.substr(1)<<"\t";
   for(int i=0;i<ures_getSize(group);++i){
     auto entry=ures_getByIndex(group,i,nullptr,&status);
     if(i)cout<<" ";
     cout<<text(entry,0)<<"-"<<text(entry,1)<<"="<<text(entry,2);
     ures_close(entry);
   }
   cout<<"\n";
   ures_close(group);
 }
 ures_close(rules);ures_close(locales);ures_close(root);
 return U_FAILURE(status);
}
