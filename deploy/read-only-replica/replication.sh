#!/bin/sh
echo 'host replication kkrepo samenet scram-sha-256' >> "$PGDATA/pg_hba.conf"
