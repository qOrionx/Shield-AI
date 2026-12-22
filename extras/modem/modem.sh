#!/system/bin/sh
# Диапазоны LTE. auto - разрешить всё, что умеет модем; scan - попробовать каждый и остаться на лучшем;
# lock N - только диапазон N; status - что сейчас. Команды идут через заводскую службу atcid, она живёт только
# во время работы скрипта.
P=/data/adb/pova; ST=$P/modem; mkdir -p $ST
SVC=atcid-daemon-u; SOCK=/dev/socket/adb_atci_socket; SP=persist.vendor.service.atci.sim
say() { echo "$(date '+%m-%d %H:%M:%S') $*" >> $ST/log; tail -n 200 $ST/log > $ST/log.t && mv $ST/log.t $ST/log; echo "$*"; }
slot() { # номер симки, через которую идёт интернет: 0 или 1
  local op; op=$(dumpsys telephony.registry | grep -oE 'mDefaultDataSubId=[0-9]+|mActiveDataSubId=[0-9]+' | tail -1 | cut -d= -f2)
  dumpsys isub | grep -oE "\[SubscriptionInfoInternal: id=${op:-x} .*simSlotIndex=[0-9]+" | grep -oE 'simSlotIndex=[0-9]+' | head -1 | cut -d= -f2; }
open_at() { if [ "$1" = 1 ]; then resetprop $SP 1; else resetprop -p --delete $SP 2>/dev/null; fi; start $SVC; local i=0; while [ ! -S $SOCK ] && [ $i -lt 20 ]; do sleep 0.1; i=$((i+1)); done; sleep 0.3; }
close_at() { stop $SVC; resetprop -p --delete $SP 2>/dev/null; }
at() { (printf "$1\r\n"; sleep ${2:-0.5}) | timeout 3 nc -U $SOCK | tr '\r' '\n' | grep -v '^$'; }
allowed() { at 'AT+EPBSE?' | grep -oE '[0-9,]{8,}' | head -1; }
mask() { case $1 in 33|34|35|36|37|38|39|40|41|42|43) echo "0,$((1<<($1-33)))";; *) echo "$((1<<($1-1))),0";; esac; }
set_lte() { at "AT+EPBSE=10,129,$1,0,0,0,0,0,0" 0.8 | grep -q OK; }
full() { [ -s $ST/full ] || at 'AT+EPBSE=?' | grep -oE '[0-9,]{8,}' | head -1 | cut -d, -f3,4 > $ST/full; cat $ST/full; }
bands() { local lo=${1%,*} hi=${1#*,} b=1; while [ $b -le 43 ]; do if [ $b -le 32 ]; then [ $(((lo>>(b-1))&1)) = 1 ] && printf "$b "; else [ $(((hi>>(b-33))&1)) = 1 ] && printf "$b "; fi; b=$((b+1)); done; }
radio() { # диапазон rsrp snr для симки $1
  dumpsys telephony.registry | awk -v s=$1 '/^ *Phone Id=/{p=$0;sub(/.*Phone Id=/,"",p)} p==s&&/mSignalStrength=/{match($0,/Lte: rssi=[-0-9]+ rsrp=[-0-9]+ rsrq=[-0-9]+ rssnr=[-0-9]+/);split(substr($0,RSTART,RLENGTH),a,/[ =]/);r=a[5];n=a[9]} p==s&&/mPhysicalChannelConfigs=/{if(match($0,/mBand=[0-9]+/))b=substr($0,RSTART+6,RLENGTH-6)} END{print (b?b:0),(r==""?0:r),(n==""?0:n)}'; }
# ждать связи на одном из диапазонов $1 до 9 с
wait_band() { local end=$(($(date +%s)+11)) b; while [ $(date +%s) -lt $end ]; do b=$(radio $2 | cut -d' ' -f1); case " $1 " in *" $b "*) ping -c1 -W1 77.88.8.8 >/dev/null 2>&1 && { NOW=$b; return 0; };; esac; sleep 0.7; done; return 1; }
sum() { local lo=0 hi=0 m b; for b in $1; do m=$(mask $b); lo=$((lo+${m%,*})); hi=$((hi+${m#*,})); done; echo $lo,$hi; }
measure() { # отклик мс, потери %, скорость Мбит/с
  local pg; pg=$(ping -c 8 -i 0.2 -W 1 ya.ru 2>/dev/null); local ms; ms=$(echo "$pg" | grep -oE '= [0-9.]+/[0-9.]+' | cut -d/ -f2 | cut -d. -f1)
  local ls; ls=$(echo "$pg" | grep -oE '[0-9]+% packet' | cut -d% -f1)
  local sp; sp=$(curl -s -L -m ${T:-4} -o /dev/null -w '%{speed_download}' "$URL" | awk '{printf "%.1f",$1*8/1e6}'); echo "${ms:-999} ${ls:-100} ${sp:-0}"; }
case $1 in
status) cat $ST/mode 2>/dev/null || echo auto; radio $(slot);;
auto)
  for s in 0 1; do open_at $s; f=$(full); [ "$(allowed | cut -d, -f3,4)" = "$f" ] || set_lte $f; close_at; done
  echo auto > $ST/mode; say "все диапазоны: $(bands $(cat $ST/full))";;
lock) s=$(slot); open_at $s; set_lte $(mask $2); close_at; echo "lock $2 $s" > $ST/mode; say "только диапазон $2"; (setsid sh $0 guard >/dev/null 2>&1 &);;
scan)
  s=$(slot); [ -n "$s" ] || { say "симка для интернета не найдена"; exit 1; }
  URL=$(curl -s -m 8 https://yandex.ru/internet/api/v0/get-probes | grep -oE '"url":"https[^"]*50mb[^"]*"' | head -1 | cut -d'"' -f4)
  open_at $s; f=$(full); all=" $(bands $f)"; best=0; top=0; : > $ST/scan
  trap 'set_lte $f; close_at; echo auto > $ST/mode; exit 1' INT TERM
  probe() { # пачка диапазонов: пробуем вместе, замеряем тот, что выбрал модем, потом остальные из пачки
    local left="$1" b
    while [ -n "$left" ]; do
      set_lte $(sum "$left"); wait_band "$left" $s || { say "диапазоны $left: не ловят"; return; }
      b=$NOW; set -- $(measure); local q=$(radio $s)
      local sc=$(awk -v m=$1 -v l=$2 -v v=$3 'BEGIN{printf "%d",(l>20)?0:v*10000/(m+60)}')
      echo "$b $q $1 $2 $3 $sc" >> $ST/scan; say "диапазон $b: уровень $(echo $q | cut -d' ' -f2), чистота $(echo $q | cut -d' ' -f3), отклик $1 мс, потери $2%, $3 Мбит/с"
      [ $sc -gt $top ] && { top=$sc; best=$b; }
      left=$(for x in $left; do [ $x = $b ] || printf "$x "; done); left=${left% }
    done; }
  have() { local o="" x; for x in $1; do case "$all" in *" $x "*) o="$o $x";; esac; done; echo $o; }
  for g in "7" "3" "1" "20 8 28 5" "38 40 41"; do g=$(have "$g"); [ -n "$g" ] && { echo "scan $g" > $ST/mode; probe "$g"; }; done
  if [ $best = 0 ]; then set_lte $f; close_at; echo auto > $ST/mode; say "лучшего нет, оставлены все"; exit 1; fi
  set_lte $(mask $best); close_at; echo "lock $best $s" > $ST/mode; say "лучший: $best"
  (setsid sh $0 guard >/dev/null 2>&1 &);;
guard) # пока закреплён один диапазон: связь пропала или стала плохой - вернуть все
  echo $$ > $ST/guard; bad=0
  while [ "$(cat $ST/guard)" = $$ ]; do
    read -r m b s < $ST/mode; [ "$m" = lock ] || exit 0
    set -- $(radio $s)
    if [ "$1" != "$b" ] || [ "$2" -lt -116 ] || [ "$2" = 0 ]; then bad=$((bad+1)); else bad=0; fi
    [ $bad -ge 2 ] && { say "диапазон $b пропал (сейчас $1, уровень $2)"; exec sh $0 auto; }
    sleep $([ $bad = 0 ] && echo 40 || echo 5)
  done;;
boot) [ "$(cut -d' ' -f1 $ST/mode 2>/dev/null)" = auto ] && [ -s $ST/full ] && exit 0; sleep 25; exec sh $0 auto;;
esac
