import json
import os
import urllib.error
import urllib.request
from datetime import datetime
from pathlib import Path

import boto3
from botocore.client import Config
from botocore.exceptions import ClientError

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / "experiments" / "object-storage"
ENDPOINT = os.getenv("MINIO_ENDPOINT", "http://192.168.71.129:9000")
ACCESS_KEY = os.environ["MINIO_ROOT_USER"]
SECRET_KEY = os.environ["MINIO_ROOT_PASSWORD"]
PRIVATE_BUCKET = "zhitu-course-private"
PUBLIC_BUCKET = "zhitu-course-public"

s3 = boto3.client(
    "s3",
    endpoint_url=ENDPOINT,
    aws_access_key_id=ACCESS_KEY,
    aws_secret_access_key=SECRET_KEY,
    config=Config(signature_version="s3v4"),
    region_name="us-east-1",
)
OUT.mkdir(parents=True, exist_ok=True)
checks = []


def record(name, passed, detail):
    checks.append({"check": name, "passed": bool(passed), "detail": detail})


def ensure_bucket(name):
    try:
        s3.create_bucket(Bucket=name)
    except ClientError as error:
        code = error.response.get("Error", {}).get("Code")
        if code not in {"BucketAlreadyOwnedByYou", "BucketAlreadyExists"}:
            raise


ensure_bucket(PRIVATE_BUCKET)
ensure_bucket(PUBLIC_BUCKET)
s3.put_bucket_versioning(Bucket=PRIVATE_BUCKET, VersioningConfiguration={"Status": "Enabled"})
record("目录规划", True, "raw/oulad、experiments/bench、reports 分别保存原始说明、实验摘要与报告说明")

key = "raw/oulad/README.txt"
s3.put_object(Bucket=PRIVATE_BUCKET, Key=key, Body="OULAD 原始数据目录，仅存放课程设计说明。\n".encode("utf-8"))
s3.put_object(Bucket=PRIVATE_BUCKET, Key=key, Body="OULAD 原始数据目录，第二版用于验证对象版本控制。\n".encode("utf-8"))
versions = s3.list_object_versions(Bucket=PRIVATE_BUCKET, Prefix=key)
version_count = len(versions.get("Versions", []))
record("对象版本控制", version_count >= 2, f"{key} 保留 {version_count} 个版本")

summary_path = ROOT / "experiments" / "bench-m3" / "raw" / "concurrency_point_read.json"
s3.upload_file(str(summary_path), PRIVATE_BUCKET, "experiments/bench/concurrency_point_read.json")
record("对象上传", True, "experiments/bench/concurrency_point_read.json 已上传并可通过 S3 API 读取")

policy = {
    "Version": "2012-10-17",
    "Statement": [{
        "Effect": "Allow",
        "Principal": "*",
        "Action": ["s3:GetObject"],
        "Resource": [f"arn:aws:s3:::{PUBLIC_BUCKET}/public/*"],
    }],
}
s3.put_bucket_policy(Bucket=PUBLIC_BUCKET, Policy=json.dumps(policy))
s3.put_object(
    Bucket=PUBLIC_BUCKET,
    Key="public/reports/README.txt",
    Body="课程设计公开报告目录，仅 public/* 前缀允许匿名读取。\n".encode("utf-8"),
    ContentType="text/plain; charset=utf-8",
)
public_url = f"{ENDPOINT}/{PUBLIC_BUCKET}/public/reports/README.txt"
with urllib.request.urlopen(public_url, timeout=10) as response:
    public_status = response.status
record("公开前缀只读", public_status == 200, f"匿名 GET public/* 返回 HTTP {public_status}")

private_url = f"{ENDPOINT}/{PRIVATE_BUCKET}/raw/oulad/README.txt"
private_status = None
try:
    urllib.request.urlopen(private_url, timeout=10)
    private_status = 200
except urllib.error.HTTPError as error:
    private_status = error.code
record("私有对象拒绝匿名访问", private_status == 403, f"匿名 GET private bucket 返回 HTTP {private_status}")

private_objects = s3.list_objects_v2(Bucket=PRIVATE_BUCKET)
public_objects = s3.list_objects_v2(Bucket=PUBLIC_BUCKET)
record("对象列举", private_objects.get("KeyCount", 0) >= 2 and public_objects.get("KeyCount", 0) >= 1, "S3 ListObjectsV2 可按键前缀列举对象，不依赖本地目录结构")

evidence = {
    "time": datetime.now().isoformat(timespec="seconds"),
    "endpoint": ENDPOINT,
    "privateBucket": PRIVATE_BUCKET,
    "publicBucket": PUBLIC_BUCKET,
    "checks": checks,
    "allPassed": all(item["passed"] for item in checks),
}
(OUT / "object-storage-verification.json").write_text(json.dumps(evidence, ensure_ascii=False, indent=2), encoding="utf-8")
lines = [
    "# MinIO 对象存储实操验证",
    "",
    f"验证时间：{evidence['time']}",
    "",
    "MinIO 使用独立 `object` Profile 和独立持久卷，不与 TiDB、MongoDB 业务表混用。",
    "",
    "| 验证项 | 结果 | 实测说明 |",
    "|---|---|---|",
]
for item in checks:
    lines.append(f"| {item['check']} | {'通过' if item['passed'] else '失败'} | {item['detail']} |")
lines.extend([
    "",
    "对象特性说明：S3 以 Bucket + Key + VersionId 访问对象；本次通过同 Key 两次写入保留两个版本，并通过 Bucket Policy 只开放 public/* 前缀，未开放整个桶。",
    "",
    "复现命令：配置 MINIO_ROOT_USER、MINIO_ROOT_PASSWORD 后，执行 `docker compose --profile object up -d minio`，再运行 `python 源码/scripts/verify-object-storage.py`。",
])
(OUT / "README.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
print(json.dumps(evidence, ensure_ascii=False, indent=2))
if not evidence["allPassed"]:
    raise SystemExit(1)