// Extract month starts from ICU4C 79.1. Compile with C++20 and pkg-config icu-i18n.
// Output columns are calendar, related year, epoch day, leap month number,
// and a bit mask with one bit per 30-day month (bit zero is the first month).
#include <unicode/ucal.h>
#include <chrono>
#include <string>
#include <cstdio>
#include <cstdlib>

using namespace std::chrono;
int main() {
 for (auto name : {"chinese","dangi"}) {
   UErrorCode status=U_ZERO_ERROR;
   UCalendar *cal=ucal_open(u"UTC",-1,(std::string("und@calendar=")+name).c_str(),UCAL_DEFAULT,&status);
   auto get=[&](UCalendarDateFields field){
      int n=ucal_get(cal,field,&status);
      if(U_FAILURE(status)) std::abort();
      return n;
   };
   int first=0, leap=0, mask=0, ordinal=0, previous=0;
   int day=sys_days{year{1600}/January/1}.time_since_epoch().count();
   for(;;){
      ucal_setMillis(cal,day*86400000.0,&status);
      int d=get(UCAL_DATE);
      if(d!=1){day+=d<=29?30-d:1; continue;}
      int month=get(UCAL_MONTH)+1;
      if(first){
         if(day-previous==30) mask|=1<<(ordinal-1);
         else if(day-previous!=29) std::abort();
      }
      if(month==1&&!get(UCAL_IS_LEAP_MONTH)){
         int y=int(year_month_day{sys_days{days{day}}}.year());
         if(first){
            if(ordinal!=(leap?13:12))std::abort();
            std::printf("%s %d %d %d %d\n",name,y-1,first,leap,mask);
         }
         if(y==2400)break;
         first=day;
         leap=mask=ordinal=0;
      }
      if(get(UCAL_IS_LEAP_MONTH))leap=month;
      ++ordinal;
      previous=day;
      day+=29;
   }
   ucal_close(cal);
 }
}
