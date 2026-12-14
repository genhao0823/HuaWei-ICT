#!/usr/bin/env python3
"""Linux 受管发布执行器。每次处理一个管理员配置的项目、环境、服务。"""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import tarfile
import tempfile
import time
from urllib import parse, request
import uuid

LIMIT = 256 * 1024 * 1024


class NoRedirect(request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


http = request.build_opener(request.ProxyHandler({}), NoRedirect())


def sync_dir(directory):
    fd = os.open(directory, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def save(path, document):
    with tempfile.NamedTemporaryFile(mode="w", dir=path.parent, delete=False) as out:
        tmp = Path(out.name)
        try:
            json.dump(document, out)
            out.flush()
            os.fsync(out.fileno())
        finally:
            out.close()
    try:
        os.replace(tmp, path)
        sync_dir(path.parent)
    finally:
        tmp.unlink(missing_ok=True)


def switch(link, target):
    if target is None:
        link.unlink(missing_ok=True)
    else:
        temp = link.parent / ("link-" + uuid.uuid4().hex)
        try:
            temp.symlink_to(target, target_is_directory=True)
            os.replace(temp, link)
        finally:
            temp.unlink(missing_ok=True)
    sync_dir(link.parent)


def unpack(archive, directory):
    total = 0
    seen = set()
    with tarfile.open(archive, "r|*") as bundle:
        for member in bundle:
            rel = PurePosixPath(member.name)
            if (rel.is_absolute() or ".." in rel.parts or
                    not (member.isdir() or member.isreg()) or member.size < 0):
                raise ValueError("归档包含不受支持的路径或文件类型")
            total += member.size
            if total > LIMIT or len(seen) >= 20000 or rel in seen:
                raise ValueError("归档过大或包含重复路径")
            seen.add(rel)
            dest = directory.joinpath(*rel.parts)
            if member.isdir():
                dest.mkdir(parents=True, exist_ok=True)
            else:
                dest.parent.mkdir(parents=True, exist_ok=True)
                with bundle.extractfile(member) as src, dest.open("xb") as out:
                    shutil.copyfileobj(src, out, 65536)
                    out.flush()
                    os.fsync(out.fileno())
    if not (directory / "index.html").is_file():
        raise ValueError("静态站点缺少 index.html")


def run(*argv):
    subprocess.run(argv, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                   stderr=subprocess.DEVNULL, timeout=60, check=True)


def probe(url, marker):
    parsed = parse.urlsplit(url)
    if parsed.scheme != "http" or parsed.hostname not in ("127.0.0.1", "::1"):
        raise ValueError("探针必须指向本机回环地址")
    for _ in range(12):
        try:
            with http.open(url, timeout=2) as response:
                if response.status == 200 and marker.encode() in response.read(65536):
                    return
        except OSError:
            pass
        time.sleep(1)
    raise RuntimeError("业务探针未就绪")


NAME = re.compile(r"[a-z][a-z0-9-]{0,62}")
SECRET_HINT = re.compile(r"(?i).*(password|secret|token|credential|private-key).*")


def env_name(key):
    return key.replace("-", "_").upper()


def frozen_config(control, task):
    """只接受中控冻结的那一版。像密钥的名字或值在写进程前拒绝，不写进文件。"""
    version = task.get("configVersionId")
    if not version:
        return {"entries": [], "secretRefs": []}
    if not re.fullmatch(r"[0-9a-fA-F-]{36}", str(version)):
        raise ValueError("配置版本标识无效")
    data = control.json(str(task["id"]) + "/config")
    if (not isinstance(data, dict) or data.get("id") != version
            or data.get("environment") != task.get("environment")
            or data.get("service") != task.get("service")):
        raise ValueError("配置与发布冻结的版本不符")
    entries = data.get("entries") or []
    refs = data.get("secretRefs") or []
    if not isinstance(entries, list) or not isinstance(refs, list) or len(entries) > 32 or len(refs) > 16:
        raise ValueError("冻结配置无法读取")
    seen = set()
    clean = []
    for entry in entries:
        if not isinstance(entry, dict):
            raise ValueError("冻结配置无法读取")
        key, value = entry.get("key"), entry.get("value")
        if (not isinstance(key, str) or not isinstance(value, str) or not NAME.fullmatch(key)
                or not value or len(value) > 256 or any(ord(ch) < 32 for ch in value)):
            raise ValueError("冻结配置无法读取")
        if SECRET_HINT.search(key) or SECRET_HINT.search(value):
            raise ValueError("配置含有不能写入进程的内容")
        if key in seen:
            raise ValueError("冻结配置无法读取")
        seen.add(key)
        clean.append({"key": key, "value": value})
    clean.sort(key=lambda item: item["key"])
    ref_names = []
    for ref in refs:
        if not isinstance(ref, str) or not NAME.fullmatch(ref) or SECRET_HINT.search(ref) or ref in seen:
            raise ValueError("配置含有不能写入进程的内容")
        seen.add(ref)
        ref_names.append(ref)
    ref_names.sort()
    mapped = [env_name(item["key"]) for item in clean]
    mapped += ["CLOIDE_SECRET_REF_" + env_name(ref) for ref in ref_names]
    if len(mapped) != len(set(mapped)):
        raise ValueError("配置项映射到了同一个进程变量")
    return {"entries": clean, "secretRefs": ref_names}


def env_line(key, value):
    escaped = value.replace("\\", "\\\\").replace('"', '\\"').replace("$", "$$")
    return key + '="' + escaped + '"\n'


def env_text(material):
    lines = [env_line(env_name(item["key"]), item["value"]) for item in material["entries"]]
    lines += [env_line("CLOIDE_SECRET_REF_" + env_name(ref), ref) for ref in material["secretRefs"]]
    return "".join(lines)


def process_pairs(material):
    pairs = [(env_name(item["key"]), item["value"]) for item in material["entries"]]
    pairs += [("CLOIDE_SECRET_REF_" + env_name(ref), ref) for ref in material["secretRefs"]]
    return pairs


def save_text(path, text):
    with tempfile.NamedTemporaryFile(mode="w", dir=path.parent, delete=False) as out:
        tmp = Path(out.name)
        try:
            out.write(text)
            out.flush()
            os.fsync(out.fileno())
        finally:
            out.close()
    try:
        os.replace(tmp, path)
        sync_dir(path.parent)
    finally:
        tmp.unlink(missing_ok=True)


def remember_config(state, generation, material):
    # 按代次留下配置，回滚时能放回上一份。不放进版本目录，版本目录是网站根。
    directory = state / "process-configs"
    directory.mkdir(exist_ok=True)
    save(directory / (str(generation) + ".json"), material)


def publish_config(state, material):
    save(state / "runtime-config.json", material)
    save_text(state / "runtime.env", env_text(material))


def material_for(state, link_target):
    if not link_target:
        return {"entries": [], "secretRefs": []}
    generation = Path(link_target).name.split("-", 1)[0]
    path = state / "process-configs" / (generation + ".json")
    if not path.is_file():
        return {"entries": [], "secretRefs": []}
    return json.loads(path.read_text())


def apply_manager(state, material):
    """一个发布账户只跑这一个服务，用户服务管理器的环境就是该进程重启后继承的环境。"""
    record = state / "manager-env.json"
    previous = json.loads(record.read_text()) if record.is_file() else []
    if previous:
        run("systemctl", "--user", "unset-environment", *previous)
    pairs = process_pairs(material)
    if pairs:
        run("systemctl", "--user", "set-environment", *[key + "=" + value for key, value in pairs])
    save(record, [key for key, _ in pairs])


class Control:
    def __init__(self, config):
        origin = parse.urlsplit(config["control"])
        if origin.scheme != "https" or not origin.hostname or origin.username or origin.password or origin.path not in ("", "/") or origin.query or origin.fragment:
            raise ValueError("中控地址必须为 HTTPS 源站")
        self.base = config["control"].rstrip("/") + "/api/release-agent/"
        secret = Path(config["token_file"]).read_text().strip()
        if not re.fullmatch(r"[a-zA-Z0-9_-]{43}", secret):
            raise ValueError("节点令牌格式错误")
        self.headers = {"X-Agent-Token": secret}
        self.node = config["server_id"]

    def open(self, route, query=None, body=None):
        query = parse.urlencode({"serverId": self.node, **(query or {})})
        req = request.Request(self.base + route + "?" + query, headers=self.headers)
        if body is not None:
            req.add_header("Content-Type", "application/json")
            req.data = json.dumps(body).encode()
        return http.open(req, timeout=30)

    def json(self, route, query=None, body=None):
        with self.open(route, query, body) as response:
            data = json.loads(response.read(32768))
        if data["code"] != 0:
            raise RuntimeError("中控未接受操作")
        return data["data"]


def prepare(config, control, task, state):
    sha = task["sha256"]
    destination = state / "versions" / (str(task["generation"]) + "-" + sha)
    versions = destination.parent
    versions.mkdir(exist_ok=True)
    if destination.exists():
        raise ValueError("版本目录已占用")
    with tempfile.TemporaryDirectory(dir=versions) as tmp:
        stage = Path(tmp)
        blob = stage / "artifact"
        digest = hashlib.sha256()
        size = 0
        with control.open(str(task["id"]) + "/content") as response, blob.open("xb") as out:
            while chunk := response.read(65536):
                size += len(chunk)
                if size > LIMIT:
                    raise ValueError("制品超出节点上限")
                digest.update(chunk)
                out.write(chunk)
            out.flush()
            os.fsync(out.fileno())
        if digest.hexdigest() != sha:
            raise ValueError("制品摘要与发布申请不匹配")
        signature = Path(config["signatures"]) / (sha + ".sig")
        run("openssl", "dgst", "-sha256", "-verify", config["public_key"],
            "-signature", str(signature), str(blob))
        content = stage / "content"
        content.mkdir()
        if task["kind"] == "static-tar":
            unpack(blob, content)
        else:
            os.replace(blob, content / "app.jar")
        for directory, _, _ in os.walk(content, topdown=False):
            sync_dir(directory)
        os.replace(content, destination)
        sync_dir(versions)
    return destination


def unit(config, op, slot):
    name = config[slot + "_unit"]
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9@_.-]{0,126}\.service", name):
        raise ValueError("服务单元名称无效")
    run("systemctl", "--user", op, name)


def delivery_of(task, config):
    """本机配置和这次发布必须是同一种投递。未声明按 HTTP，避免旧任务改走消费者链接。"""
    requested = task.get("delivery") or "http"
    local = config.get("delivery") or "http"
    if requested not in ("http", "consumer") or local not in ("http", "consumer"):
        raise ValueError("发布投递方式无效")
    if requested != local:
        raise ValueError("发布投递方式与本机服务不符")
    if requested == "consumer":
        if task.get("kind") != "java-jar":
            raise ValueError("后台消费者只接受 Java 包")
        for key in ("consumer_unit", "consumer_probe", "candidate_unit", "candidate_probe"):
            if not config.get(key):
                raise ValueError("后台消费者缺少本机单元或探针")
    return requested


def deploy(config, control, task, state):
    delivery = delivery_of(task, config)
    # 消费者用自己的链接和单元。站点活动链接留给 HTTP，失败时也不去动它。
    link_name = "consumer" if delivery == "consumer" else "active"
    link = state / link_name
    previous = os.readlink(link) if link.is_symlink() else None
    if link.exists() and previous is None:
        raise ValueError("活动版本必须使用执行器管理的符号链接")
    is_jar = task["kind"] == "java-jar"
    probe_url = config["consumer_probe"] if delivery == "consumer" else config["active_probe"]
    unit_slot = "consumer" if delivery == "consumer" else "active"
    version = prepare(config, control, task, state)
    material = frozen_config(control, task)
    remember_config(state, task["generation"], material)
    try:
        if is_jar:
            candidate = state / "candidate"
            switch(candidate, version)
            try:
                publish_config(state, material)
                apply_manager(state, material)
                unit(config, "restart", "candidate")
                probe(config["candidate_probe"], config["probe_contains"])
            finally:
                unit(config, "stop", "candidate")
        switch(link, version)
        publish_config(state, material)
        if is_jar:
            apply_manager(state, material)
            unit(config, "restart", unit_slot)
        probe(probe_url, config["probe_contains"])
    except Exception as error:
        try:
            switch(link, previous)
            restored = material_for(state, previous)
            publish_config(state, restored)
            if is_jar:
                apply_manager(state, restored)
                unit(config, "restart" if previous else "stop", unit_slot)
            if previous:
                probe(probe_url, config["probe_contains"])
        except Exception:
            return "uncertain", "恢复上一版本时无法确认健康状态，请核对节点和业务探针"
        return "failed", "候选版本切换失败，已恢复发布前的目标；" + type(error).__name__
    if delivery == "consumer":
        return "healthy", "制品签名和摘要校验成功，后台消费者探针通过"
    return "healthy", "制品签名和摘要校验成功，活动版本业务探针通过"


def execute(config, control, state):
    journal = state / "release.json"
    record = json.loads(journal.read_text()) if journal.exists() else None
    if record and not record.get("acked"):
        if "receipt" not in record:
            record["receipt"] = {"sha256": record["sha"], "status": "uncertain",
                                 "evidence": "节点在记录终态前中断，请核对活动版本和探针"}
            save(journal, record)
        control.json(str(record["id"]) + "/receipt", body=record["receipt"])
        record["acked"] = True
        save(journal, record)
    selection = {"projectId": config["project_id"], "environment": config["environment"],
                 "service": config["service"]}
    task = control.json("next", {**selection, "delivery": config.get("delivery") or "http"})
    if not task:
        return
    if (any(task.get(k) != v for k, v in selection.items())
            or task.get("serverId") != config["server_id"]
            or type(task.get("generation")) is not int
            or not re.fullmatch(r"[a-f0-9]{64}", task.get("sha256", ""))
            or not re.fullmatch(r"[0-9a-fA-F-]{36}|[0-9]+", str(task.get("id", "")))):
        raise ValueError("作业与本地授权的项目、节点或服务不符")
    if record and record["id"] == task["id"]:
        if record["sha"] != task["sha256"] or record["generation"] != task["generation"]:
            raise ValueError("同一发布的身份或内容出现冲突")
        control.json(str(record["id"]) + "/receipt", body=record["receipt"])
        return
    if record and task["generation"] <= record["generation"]:
        raise ValueError("拒绝执行过期发布")
    record = {"id": task["id"], "sha": task["sha256"], "generation": task["generation"]}
    save(journal, record)
    try:
        if task["kind"] != config["kind"] or task["kind"] not in ("static-tar", "java-jar"):
            raise ValueError("本地服务不支持该制品类型")
        status, evidence = deploy(config, control, task, state)
    except (ValueError, OSError, subprocess.SubprocessError, RuntimeError, tarfile.TarError) as error:
        status, evidence = "failed", "版本预检或候选实例准备失败；" + type(error).__name__
    receipt = {"sha256": task["sha256"], "status": status, "evidence": evidence}
    record["receipt"] = receipt
    save(journal, record)
    control.json(str(task["id"]) + "/receipt", body=receipt)
    record["acked"] = True
    save(journal, record)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("config", type=Path)
    args = parser.parse_args()
    if os.geteuid() == 0:
        parser.error("使用专用非 root 发布账户运行")
    config = json.loads(args.config.read_text())
    state = Path(config["state"]).resolve(strict=True)
    with (state / "release.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        execute(config, Control(config), state)


if __name__ == "__main__":
    main()
