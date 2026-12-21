"""在随包的 Python 容器内，从标准输入恢复清单中的对象。"""
import hashlib
import io
import json
import os
import sys
import tarfile
from urllib.parse import urlparse

from minio import Minio
from minio.error import S3Error


def stored_digest(client, bucket, key):
    try:
        response = client.get_object(bucket, key)
    except S3Error as error:
        if error.code == "NoSuchKey":
            return None
        raise
    try:
        return hashlib.file_digest(response, "sha256").hexdigest()
    finally:
        response.close()
        response.release_conn()


def restore():
    records = json.loads(sys.argv[1])
    pending = {"objects/" + str(item["id"]): item for item in records}
    endpoint = urlparse(os.environ["MINIO_ENDPOINT"])
    client = Minio(endpoint.netloc, os.environ["MINIO_ACCESS_KEY"],
                   os.environ["MINIO_SECRET_KEY"], secure=endpoint.scheme == "https")
    for bucket in {item["bucket"] for item in records}:
        if not client.bucket_exists(bucket):
            client.make_bucket(bucket)
    with tarfile.open(fileobj=sys.stdin.buffer, mode="r|gz") as archive:
        for member in archive:
            item = pending.pop(member.name)
            if not member.isfile() or member.size != item["size"]:
                raise ValueError("演示对象大小不符：" + member.name)
            body = archive.extractfile(member).read()
            digest = hashlib.sha256(body).hexdigest()
            if digest != item["sha256"]:
                raise ValueError("演示对象校验失败：" + member.name)
            bucket, key = item["bucket"], item["key"]
            current = stored_digest(client, bucket, key)
            if current == digest:
                continue
            if current is not None:
                raise ValueError("目标位置已有不同文件：" + key)
            client.put_object(bucket, key, io.BytesIO(body), len(body), content_type=item["mime"])
            if stored_digest(client, bucket, key) != digest:
                raise IOError("写入后校验失败：" + key)
    if pending:
        raise ValueError("压缩包缺少文件：" + ", ".join(pending))
    print(f"已核对 {len(records)} 个 MinIO 演示对象。")


restore()
