#!/usr/bin/env python3
"""独立的 AWS SigV4（S3）参考实现，只用 Python 标准库。

用途：为 S3CompatibleObjectClientTests.sigV4CanonicalRequestAndSignatureArePinnedToAnIndependentReference
生成期望的规范请求与签名，避免用被测 Java 代码给自己出题。

运行 `python3 scripts/api-test/sigv4_reference.py`：先复现 AWS S3 文档 GET Object 示例签名作自校验，
不一致则退出码 1；一致后打印测试用到的两组期望值。示例凭据均为 AWS 文档或测试占位值，不是真实密钥。
"""
import hashlib
import hmac
import sys

EMPTY = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"


def _hmac(key: bytes, msg: str) -> bytes:
    return hmac.new(key, msg.encode(), hashlib.sha256).digest()


def sign(method, path, headers, payload, secret, region, amz_date):
    """返回 (规范请求, SignedHeaders, 签名)。headers 的 key 需为小写。"""
    keys = sorted(headers)
    canonical = "\n".join([
        method, path, "",
        "".join(f"{k}:{headers[k]}\n" for k in keys),
        ";".join(keys), payload,
    ])
    scope = f"{amz_date[:8]}/{region}/s3/aws4_request"
    to_sign = "\n".join(["AWS4-HMAC-SHA256", amz_date, scope, hashlib.sha256(canonical.encode()).hexdigest()])
    key = _hmac(_hmac(_hmac(_hmac(("AWS4" + secret).encode(), amz_date[:8]), region), "s3"), "aws4_request")
    return canonical, ";".join(keys), hmac.new(key, to_sign.encode(), hashlib.sha256).hexdigest()


def main() -> int:
    # AWS S3 文档 "Signature Calculations for the Authorization Header" 的 GET Object 示例。
    _, _, aws = sign("GET", "/test.txt", {
        "host": "examplebucket.s3.amazonaws.com", "range": "bytes=0-9",
        "x-amz-content-sha256": EMPTY, "x-amz-date": "20130524T000000Z",
    }, EMPTY, "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY", "us-east-1", "20130524T000000Z")
    expected = "f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41"
    if aws != expected:
        print(f"self-check failed: {aws} != {expected}", file=sys.stderr)
        return 1
    print("self-check ok (AWS GET Object example)")
    amz = "20261202T080000Z"
    for name, method, path, headers, payload in [
        ("obs-virtual-head", "HEAD", "/artifacts/ab/" + "a" * 64 + "/blob",
         {"host": "cloide-prod.obs.cn-north-4.myhuaweicloud.com"}, EMPTY),
        ("loopback-path-put", "PUT", "/cloide-dev/ab/file%20name%2B1.bin",
         {"content-type": "application/octet-stream", "host": "127.0.0.1:9000"}, "b" * 64),
    ]:
        all_headers = dict(headers, **{"x-amz-content-sha256": payload, "x-amz-date": amz})
        canonical, signed, signature = sign(method, path, all_headers, payload, "SECRETEXAMPLE", "cn-north-4", amz)
        print(f"{name}: SignedHeaders={signed} Signature={signature}")
        print("  canonical=" + repr(canonical))
    return 0


if __name__ == "__main__":
    sys.exit(main())
