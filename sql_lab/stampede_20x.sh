#!/usr/bin/env bash
# Run the locked stampede 20 times; every run must show 50 transfers, balance 0, debits = credits.
set -u
fail=0
for i in $(seq 1 20); do
  bash "$(dirname "$0")/reset_db.sh" wallet_locked >/dev/null 2>&1
  psql -d wallet_locked -q -f "$(dirname "$0")/stampede_setup.sql"
  pgbench -n -d wallet_locked -c 100 -j 8 -t 1 -f "$(dirname "$0")/locked.pgbench" >/dev/null 2>&1
  row=$(psql -d wallet_locked -At -F, -f "$(dirname "$0")/stampede_report.sql")
  IFS=, read -r n stored computed d c <<<"$row"
  if [ "$n" = 50 ] && [ "$stored" = 0 ] && [ "$computed" = 0 ] && [ "$d" = "$c" ]; then echo "run $i OK  ($row)"; else echo "run $i FAIL ($row)"; fail=1; fi
done
exit $fail
