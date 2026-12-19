"""Local writable source and physical PG or GTID MySQL replica."""
import os
from pathlib import Path
import subprocess as sp
import time

os.chdir(Path(__file__).resolve().parents[2])
env = dict(line.split("=", 1) for line in Path(".local/lab.env").read_text().splitlines())
mysql = os.environ.get("DB_ENGINE", "postgresql") == "mysql"
destination = Path(".local/dst-mysql" if mysql else ".local/dst")
destination.mkdir(exist_ok=True)


def sql(db, query, schema=True):
    if mysql:
        cmd = [
            "sh",
            "-ec",
            'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot --batch --skip-column-names --raw'
            + (" kkrepo" if schema else ""),
        ]
    else:
        cmd = ["psql", "-XAtq", "-U", "kkrepo", "-v", "ON_ERROR_STOP=1"]
    return sp.check_output(
        ["deploy/read-only-replica/dc", "exec", "-T", db, *cmd], input=query, text=True, timeout=40
    ).strip()


def catchup():
    if mysql:
        head = sql("pg", "SELECT @@GLOBAL.gtid_executed", False)
        if sql("replica", f"SELECT WAIT_FOR_EXECUTED_GTID_SET('{head}',25)", False) != "0":
            raise RuntimeError("GTID timeout")
        return
    lsn = sql("pg", "select pg_current_wal_flush_lsn()")
    for _ in range(50):
        if (
            sql(
                "replica",
                f"select pg_is_in_recovery() and pg_last_wal_replay_lsn() >= '{lsn}'::pg_lsn",
            )
            == "t"
        ):
            return
        time.sleep(0.1)
    raise RuntimeError("WAL timeout")


def bootstrap():
    if mysql:
        if not sql("replica", "SHOW REPLICA STATUS", False):
            sql(
                "pg",
                f"""
              CREATE DATABASE IF NOT EXISTS kkrepo CHARACTER SET utf8mb4;
              CREATE USER IF NOT EXISTS 'sync'@'%' IDENTIFIED BY '{env["REPLPASS"]}';
              GRANT REPLICATION SLAVE ON *.* TO 'sync'@'%';
              CREATE USER IF NOT EXISTS 'kkrepo'@'%' IDENTIFIED BY '{env["DBPASS"]}';
              GRANT ALL ON kkrepo.* TO 'kkrepo'@'%';
              CREATE USER IF NOT EXISTS 'kkreader'@'%' IDENTIFIED BY '{env["ROPASS"]}';
              GRANT SELECT ON kkrepo.* TO 'kkreader'@'%';
            """,
                False,
            )
            sql(
                "replica",
                f"""
              CHANGE REPLICATION SOURCE TO SOURCE_HOST='pg',SOURCE_USER='sync',
                SOURCE_PASSWORD='{env["REPLPASS"]}',SOURCE_AUTO_POSITION=1,
                GET_SOURCE_PUBLIC_KEY=1,SOURCE_CONNECT_RETRY=1;
              START REPLICA;
            """,
                False,
            )
        sql("replica", "SET PERSIST super_read_only=ON", False)
        catchup()
        if sql("replica", "SELECT @@global.super_read_only") != "1":
            raise RuntimeError("MySQL replica is writable")


def check_replica():
    if mysql:
        assert sql("replica", "SELECT @@global.super_read_only,@@global.read_only") == "1\t1"
        grants = sql("replica", "SHOW GRANTS FOR 'kkreader'@'%'").splitlines()
        assert any(line.startswith("GRANT SELECT ON `kkrepo`.*") for line in grants)
        assert all(line.startswith(("GRANT USAGE ON", "GRANT SELECT ON")) for line in grants)
        assert (
            sql(
                "replica",
                "SELECT SERVICE_STATE FROM performance_schema.replication_connection_status",
            )
            == "ON"
        )
        assert (
            sql(
                "replica", "SELECT SERVICE_STATE FROM performance_schema.replication_applier_status"
            )
            == "ON"
        )
    else:
        assert (
            sql("replica", "SELECT pg_is_in_recovery(),status FROM pg_stat_wal_receiver;")
            == "t|streaming"
        )
        assert (
            sql(
                "replica",
                """select count(*) from pg_tables where schemaname='public' and
        has_table_privilege('kkreader', format('%I.%I',schemaname,tablename), 'INSERT,UPDATE,DELETE,TRUNCATE')""",
            )
            == "0"
        )


def check_writes():
    if mysql:
        # Flyway probes a performance_schema view at startup. Do not grant the
        # replica user access to other sessions' variables just to suppress it.
        counts = sql(
            "replica",
            """SELECT
            SUM(IF(event_name='statement/sql/select',count_star,0)),
            SUM(IF(event_name REGEXP '/(insert|update|delete|replace|alter|truncate|create|drop|load|call|grant|revoke)',count_star,0)),
            SUM(sum_errors)
          FROM performance_schema.events_statements_summary_by_account_by_event_name
          WHERE USER='kkreader'""",
        )
        selects, writes, errors = map(int, counts.split())
        probes = int(
            sql(
                "replica",
                """SELECT COALESCE(SUM(sum_errors),0)
          FROM performance_schema.events_statements_summary_by_digest
          WHERE digest_text='SELECT `variable_name` FROM `performance_schema` . `user_variables_by_thread` WHERE `variable_value` IS NOT NULL'""",
            )
        )
        assert selects > 0 and not writes and errors == probes, (counts, probes)
        print("kkreader SELECTs", selects, "denied metadata probes", probes)
    else:
        for line in sp.check_output(["deploy/read-only-replica/dc", "logs", "replica"], text=True).splitlines():
            if "kkreader@" in line and any(
                k in line for k in ("ERROR:", "statement:", "execute ", "STATEMENT:")
            ):
                raise RuntimeError("unexpected statement on standby: " + line[:160])
    for line in sp.check_output(["deploy/read-only-replica/dc", "logs", "reader"], text=True).splitlines():
        if any(
            s in line.lower()
            for s in (
                "connection is read-only",
                "read-only transaction",
                "cannot execute statement in a read-only",
                "failed to create file blob staging",
            )
        ):
            raise RuntimeError("unexpected write attempt: " + line[:120])
    print("no unexpected SQL errors or DML by kkreader")


def pause():
    if mysql:
        sql("replica", "STOP REPLICA SQL_THREAD")
    else:
        sql("replica", "select pg_wal_replay_pause()")
        for _ in range(50):
            if sql("replica", "select pg_get_wal_replay_pause_state()") == "paused":
                return
            time.sleep(0.1)
        raise RuntimeError("standby did not pause")


def resume():
    sql("replica", "START REPLICA SQL_THREAD" if mysql else "select pg_wal_replay_resume()")


if __name__ == "__main__":
    bootstrap()
