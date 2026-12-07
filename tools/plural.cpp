// ICU4C 79.1. Emit the cardinal and ordinal conditions once per distinct rule set.
#include <unicode/plurrule.h>
#include <unicode/uloc.h>
#include <iostream>
#include <map>
#include <memory>
#include <string>
using namespace icu;
using namespace std;
int main(){
 map<string,string> groups;
 for(int i=0;i<uloc_countAvailable();++i){
   Locale loc(uloc_getAvailable(i));
   for(auto type:{UPLURAL_TYPE_CARDINAL,UPLURAL_TYPE_ORDINAL}){
     UErrorCode status=U_ZERO_ERROR;
     unique_ptr<PluralRules> rules(PluralRules::forLocale(loc,type,status));
     if(U_FAILURE(status))return 1;
     string name=loc.toLanguageTag<string>(status),data;
     rules->getRules().toUTF8String(data);
     if(U_FAILURE(status))return 1;
     while(!data.empty() && data.back()==' ')data.pop_back();
     groups[data]+=(type==UPLURAL_TYPE_CARDINAL?" ":" !")+name;
   }
 }
 for(auto& [data,names]:groups)cout<<names.substr(1)<<"\t"<<data<<"\n";
}
