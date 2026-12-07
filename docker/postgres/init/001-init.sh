#!/bin/sh
set -eu

ddl=$(mktemp)
trap 'rm -f "$ddl"' EXIT
# PostgreSQL uses VARCHAR for the openGauss NVARCHAR2 type in the installation scripts.
sed 's/NVARCHAR2(/VARCHAR(/g' /init-20260718.sql /init-workbench.sql > "$ddl"
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
    -c 'CREATE SCHEMA IF NOT EXISTS supervisor_dev AUTHORIZATION fin_supervisor;' \
    -c 'SET search_path TO supervisor_dev;' -f "$ddl"
