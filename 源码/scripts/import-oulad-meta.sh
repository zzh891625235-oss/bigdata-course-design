#!/usr/bin/env bash
# 导入 OULAD 官方随包的三张小型维表到 TiDB（在能访问 TiDB 4000 端口的机器上执行）
# 用法：bash scripts/import-oulad-meta.sh [OULAD解压目录] [TiDB主机] [TiDB端口]
# 默认：OULAD_DIR=../../data-sources/oulad/extracted  HOST=192.168.71.129  PORT=4000
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OULAD_DIR="${1:-${SCRIPT_DIR}/../../data-sources/oulad/extracted}"
DB_HOST="${2:-192.168.71.129}"
DB_PORT="${3:-4000}"
DB_NAME="${DB_NAME:-zhitu_ai}"

MYSQL=(mysql -h "${DB_HOST}" -P "${DB_PORT}" -u root --local-infile=1 "${DB_NAME}")
if ! mysql -h "${DB_HOST}" -P "${DB_PORT}" -u root -e "SELECT 1" >/dev/null 2>&1; then
  # 无 root TCP 免密时回退到本地 mysql 默认 socket
  MYSQL=(mysql --local-infile=1 "${DB_NAME}")
fi

"${MYSQL[@]}" < "${SCRIPT_DIR}/../database/oulad-analytics-tables.sql"

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "${TMP_DIR}"' EXIT

# OULAD 原始 CSV 为 CRLF 换行，TiDB 严格 CSV 解析器会报 unterminated quoted field，需先转 LF；
# 同时将 ? 占位替换为 Unknown。
for name in vle studentInfo courses; do
  sed 's/\r$//; s/"?"/"Unknown"/g' "${OULAD_DIR}/${name}.csv" > "${TMP_DIR}/${name}_lf.csv"
done

# mysql 客户端开启 --local-infile=1 后，文件内容通过 MySQL 协议流式传给 TiDB 解析，
# 无需 TiDB 容器挂载本地目录；已在 TiDB v7.5.1 Docker 环境实测通过。
"${MYSQL[@]}" <<SQL
TRUNCATE TABLE oulad_vle_resource;
TRUNCATE TABLE oulad_student_info;
TRUNCATE TABLE oulad_course;
LOAD DATA LOCAL INFILE '${TMP_DIR}/vle_lf.csv' INTO TABLE oulad_vle_resource
FIELDS TERMINATED BY ',' ENCLOSED BY '"' LINES TERMINATED BY '\n'
IGNORE 1 LINES (id_site, code_module, code_presentation, activity_type, week_from, week_to);
LOAD DATA LOCAL INFILE '${TMP_DIR}/studentInfo_lf.csv' INTO TABLE oulad_student_info
FIELDS TERMINATED BY ',' ENCLOSED BY '"' LINES TERMINATED BY '\n'
IGNORE 1 LINES (code_module, code_presentation, id_student, gender, region, highest_education, imd_band, age_band, num_of_prev_attempts, studied_credits, disability, final_result);
LOAD DATA LOCAL INFILE '${TMP_DIR}/courses_lf.csv' INTO TABLE oulad_course
FIELDS TERMINATED BY ',' ENCLOSED BY '"' LINES TERMINATED BY '\n'
IGNORE 1 LINES (code_module, code_presentation, module_presentation_length);
SELECT (SELECT COUNT(*) FROM oulad_vle_resource) AS vle_cnt,
       (SELECT COUNT(*) FROM oulad_student_info) AS stu_info_cnt,
       (SELECT COUNT(*) FROM oulad_course) AS course_cnt;
SQL
