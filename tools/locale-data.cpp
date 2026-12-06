// ICU4C 79.1, C++20. Emit likely-subtag exceptions and country time zones.
// Only the data is used by Java, with no link to the host ICU installation.
#include <unicode/uloc.h>
#include <unicode/uscript.h>
#include <unicode/ucal.h>
#include <iostream>
#include <set>
#include <map>
#include <string>
#include <algorithm>
using namespace std;

string likely(string name){
 UErrorCode e=U_ZERO_ERROR;
 char buf[256],tag[256];
 uloc_addLikelySubtags(name.c_str(),buf,sizeof buf,&e);
 uloc_toLanguageTag(buf,tag,sizeof tag,true,&e);
 if(U_FAILURE(e)) throw runtime_error(name);
 return tag;
}
int main(){
 set<string> langs={"und"},regions={"001","150","419"},scripts;
 for(auto l=uloc_getISOLanguages();*l;l++)langs.insert(*l);
 for(auto c=uloc_getISOCountries();*c;c++)regions.insert(*c);
 for(int i=0;i<uloc_countAvailable();i++){
   string name=uloc_getAvailable(i);
   langs.insert(name.substr(0,name.find('_')));
 }
 for(int i=0;i<USCRIPT_CODE_LIMIT;i++){
   auto code=static_cast<UScriptCode>(i);
   const char *name=uscript_getShortName(code);
   if(!name || uscript_getUsage(code)==USCRIPT_USAGE_NOT_ENCODED)continue;
   scripts.insert(name);
   cout<<"direction "<<name<<" "<<(uscript_isRightToLeft(code)?"rtl":"ltr")<<"\n";
 }
 map<string,string> groups;
 auto write=[&](string key,string val){
   replace(key.begin(),key.end(),'_','-');
   if(key.find('-')==string::npos && val.starts_with(key+"-")){
     groups[val.substr(key.size()+1)]+=" "+key;
   }else if(key!=val)cout<<"likely "<<key<<" "<<val<<"\n";
 };
 for(auto &l:langs){
   auto base=likely(l);
   write(l,base);
   auto split=base.rfind('-'),first=base.find('-');
   if(split==first)continue;
   for(auto &s:scripts){
    auto id=l+"_"+s, full=likely(id);
    if(base.substr(0,first+1)+s+base.substr(split)!=full)write(id,full);
    if(l=="und")for(auto &r:regions){
      auto pair=likely(id+"_"+r);
      if(pair!=full.substr(0,full.rfind('-')+1)+r)write(id+"_"+r,pair);
    }
   }
   for(auto &r:regions){
    auto id=l+"_"+r, full=likely(id);
    if(base.substr(0,split+1)+r!=full)write(id,full);
   }
 }
 for(char a='a';a<='z';a++)
   for(char b='a';b<='z';b++)
     for(char c='a';c<='z';c++){
       string name{a,b,c};
       if(!langs.contains(name)){
         string full=likely(name);
         if(count(full.begin(),full.end(),'-')==2)write(name,full);
       }
     }
 for(auto &[pair,languages]:groups)cout<<"languages "<<pair<<languages<<"\n";
 for(auto &r:regions){
  UErrorCode e=U_ZERO_ERROR;
  auto zones=ucal_openTimeZoneIDEnumeration(UCAL_ZONE_TYPE_CANONICAL_LOCATION,r.c_str(),nullptr,&e);
  while(auto zone=uenum_next(zones,nullptr,&e))cout<<"zone "<<r<<" "<<zone<<"\n";
  uenum_close(zones);
  if(U_FAILURE(e))return 1;
 }
}
