# 等在線人數到 N（只讀本場 connections log）；最多等 MAXMIN 分鐘。用法：players-wait.sh [N=45] [MAXMIN=0 只印一次]
set +e +u
N=${1:-45}; MAXMIN=${2:-0}
end=$(( $(date +%s) + MAXMIN * 60 ))
while :; do
  n=$(python3 - <<'EOF'
import glob, re
online = set()
for c in glob.glob("/home/pzserver/Zomboid/Logs/*_connections.txt"):
    for line in open(c, "rb"):
        m = re.match(rb'\[[^\]]+\] event="(fully-connected|disconnect)".*?guid="(\d+)"', line)
        if m:
            (online.add if m.group(1) == b"fully-connected" else online.discard)(m.group(2))
print(len(online))
EOF
)
  echo "$(date +%T) online=$n"
  [ "$n" -ge "$N" ] && { echo "REACHED"; exit 0; }
  [ "$(date +%s)" -ge "$end" ] && { echo "NOT_YET"; exit 1; }
  sleep 60
done
