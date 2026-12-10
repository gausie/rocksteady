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
      // Hong Kong Observatory Gregorian-Lunar Calendar Conversion Tables
      // https://www.hko.gov.hk/en/gts/time/calendar/pdf/files/{1987,2027,2030}e.pdf
      // Keep the ICU cursor separate so adjacent month lengths stay consistent.
      int start=day;
      bool chinese=std::string_view(name)=="chinese";
      if(chinese && month==1 && !get(UCAL_IS_LEAP_MONTH)){
        int y=int(year_month_day{sys_days{days{day}}}.year());
        if(y==2027)start=sys_days{year{y}/February/6}.time_since_epoch().count();
        if(y==2030)start=sys_days{year{y}/February/3}.time_since_epoch().count();
      }
      if(first){
         if(start-previous==30) mask|=1<<(ordinal-1);
         else if(start-previous!=29) std::abort();
      }
      if(month==1&&!get(UCAL_IS_LEAP_MONTH)){
         int y=int(year_month_day{sys_days{days{day}}}.year());
         if(first){
            if(ordinal!=(leap?13:12))std::abort();
            if(chinese && y-1==1987)leap=6;
            std::printf("%s %d %d %d %d\n",name,y-1,first,leap,mask);
         }
         if(y==2400)break;
         first=start;
         leap=mask=ordinal=0;
      }
      if(get(UCAL_IS_LEAP_MONTH))leap=month;
      ++ordinal;
      previous=start;
      day+=29;
   }
   ucal_close(cal);
 }
}
