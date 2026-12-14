#!/usr/bin/env python3
"""固定单个企业工作区的低权限生命周期管理器。Linux、bubblewrap、Python 3.8+。"""
import argparse
import fcntl
import http.client
import json
import os
from pathlib import Path
import re
import signal
import socket
import subprocess
import threading
import time
from urllib import error, parse, request
import uuid
from socket_relay import Relay, connect_ide


class BlockRedirect(request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, message, headers, newurl):
        return None


class Control:
    def __init__(self, config):
        origin = parse.urlsplit(config["control"])
        if (origin.scheme != "https" or not origin.hostname or origin.path not in ("", "/")
                or origin.username or origin.password or origin.fragment or origin.query):
            raise ValueError("invalid HTTPS origin")
        self.workspace = str(uuid.UUID(config["workspace_id"]))
        self.project = int(config["project_id"])
        self.server = int(config["server_id"])
        self.hostname = config["hostname"]
        self.base = config["control"].rstrip("/") + "/api/workspace-agent/" + self.workspace + "/"
        self.token = Path(config["token_file"]).read_text().strip()
        if not re.fullmatch(r"[A-Za-z0-9_-]{43}", self.token):
            raise ValueError("invalid node token")
        self.http = request.build_opener(request.ProxyHandler({}), BlockRedirect())

    def call(self, route, body=None):
        url = self.base + route + "?" + parse.urlencode({"serverId":self.server})
        req = request.Request(url, headers={"X-Agent-Token":self.token})
        if body is not None:
            req.data = json.dumps(body).encode()
            req.add_header("Content-Type","application/json")
        with self.http.open(req, timeout=5) as response:
            envelope=json.loads(response.read(16384))
        if envelope["code"] != 0:
            raise RuntimeError("control rejected request")
        return envelope["data"]

    def desired(self):
        row=self.call("runtime")
        commit=row.get("commitSha")
        if (row.get("id") != self.workspace or row.get("projectId") != self.project or row.get("serverId") != self.server
                or row.get("hostname") != self.hostname or row.get("desired") not in ("running","sleeping","observe")
                or type(row.get("generation")) is not int or row["generation"] < 1
                or (commit is not None and re.fullmatch(r"[0-9a-f]{40}",commit) is None)):
            raise ValueError("workspace target mismatch")
        return row["desired"],row["generation"],commit


class Instance:
    def __init__(self, config):
        self.root=Path(config["rootfs"]).resolve(strict=True)
        self.repo=Path(config["repository"]).resolve(strict=True)
        self.home=Path(config["ide_home"]).resolve(strict=True)
        self.runtime=Path(config["socket_directory"]).resolve(strict=True)
        self.private_proc=config.get("proc_mode","private")
        if self.private_proc not in ("private","empty"):
            raise ValueError("invalid proc mode")
        # The isolated process may write only these three explicitly dedicated directories.
        paths=[self.root,self.repo,self.home,self.runtime]
        token=Path(config["token_file"]).resolve(strict=True)
        self.gateway=Path(config["gateway_socket"])
        private=self.gateway.parent.resolve(strict=True)
        if (any(not p.is_dir() or p == Path("/") for p in paths)
                or any(p==q or p in q.parents for i,p in enumerate(paths) for j,q in enumerate(paths) if i!=j)
                or any(p==token or p in token.parents or p==private or p in private.parents for p in paths)):
            raise ValueError("workspace directories and management credentials must be isolated")
        self.proc=None

    def start(self):
        path=self.runtime/"ide.sock"
        if path.exists():
            if not path.is_socket():
                raise ValueError("invalid workspace socket")
            path.unlink()
        proc_mount=["--proc","/proc"] if self.private_proc=="private" else ["--tmpfs","/proc","--remount-ro","/proc"]
        args=["bwrap","--unshare-all","--new-session","--die-with-parent","--cap-drop","ALL","--clearenv",
              "--ro-bind",str(self.root),"/","--bind",str(self.repo),"/work","--bind",str(self.home),"/home/ide",
              "--bind",str(self.runtime),"/run","--dev","/dev",*proc_mount,"--size","268435456","--tmpfs","/tmp",
              "--chdir","/work","--setenv","HOME","/home/ide","--setenv","SHELL","/bin/sh","--setenv","LANG","C.UTF-8",
              "--setenv","PATH","/usr/bin:/bin","--","/opt/code-server/lib/node","/opt/code-server",
              "--socket","/run/ide.sock","--auth","none","--disable-proxy","--disable-update-check",
              "--disable-telemetry","--user-data-dir","/home/ide/data","--extensions-dir","/home/ide/extensions","/work"]
        self.proc=subprocess.Popen(args,start_new_session=True,stdin=subprocess.DEVNULL,
                                   env={"PATH":"/usr/bin:/bin","LANG":"C.UTF-8"})

    def ready(self):
        if self.proc is None or self.proc.poll() is not None:
            return False
        try:
            with connect_ide(self.runtime/"ide.sock") as channel:
                channel.settimeout(1)
                channel.sendall(b"GET /healthz HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
                response=http.client.HTTPResponse(channel)
                response.begin()
                return response.status == 200
        except (OSError,http.client.HTTPException):
            return False

    def stop(self):
        if self.proc is not None and self.proc.poll() is None:
            os.killpg(self.proc.pid,signal.SIGTERM)
            try:
                self.proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                os.killpg(self.proc.pid,signal.SIGKILL)
                self.proc.wait(timeout=5)
        self.proc=None


# Host-side checkout only. Repo hooks, fsmonitor, and the manager environment stay out.
GIT_ENV={"PATH":"/usr/bin:/bin","LANG":"C.UTF-8","LC_ALL":"C","GIT_TERMINAL_PROMPT":"0",
         "GIT_CONFIG_NOSYSTEM":"1","GIT_CONFIG_GLOBAL":"/dev/null","GIT_CONFIG_SYSTEM":"/dev/null"}


def git_bytes(repo, args, limit=262144, ok=(0,)):
    command=["git","--no-optional-locks","-C",str(repo),
             "-c","core.hooksPath=/dev/null","-c","core.fsmonitor=","-c","core.sshCommand=false",
             "-c","protocol.allow=never",*args]
    try:
        proc=subprocess.Popen(command,env=GIT_ENV,stdin=subprocess.DEVNULL,
                              stdout=subprocess.PIPE,stderr=subprocess.DEVNULL)
    except OSError:
        return None
    timed_out={"value":False}
    def expire():
        timed_out["value"]=True
        proc.kill()
    timer=threading.Timer(5,expire)
    timer.start()
    try:
        raw=proc.stdout.read(limit+1)
        code=proc.wait()
    finally:
        timer.cancel()
        if proc.poll() is None:
            proc.kill()
            proc.wait()
        proc.stdout.close()
    truncated=len(raw)>limit
    if timed_out["value"] and not truncated:
        return None
    if truncated:
        return raw[:limit],True
    if code not in ok:
        return None
    return raw,False


def parse_status(raw, truncated):
    parts=raw.split(b"\0")
    if parts and parts[-1]==b"":
        parts.pop()
    elif truncated and parts:
        parts.pop()
    changed=[]
    untracked_paths=[]
    untracked=0
    clean=True
    index=0
    while index<len(parts):
        entry=parts[index]
        index+=1
        if len(entry)<3 or entry[2:3]!=b" ":
            clean=False
            continue
        kind=entry[:2]
        path=entry[3:]
        if kind[:1] in (b"R",b"C") or kind[1:2] in (b"R",b"C"):
            if index>=len(parts):
                clean=False
                break
            index+=1
        text=path.decode("utf-8","surrogateescape")
        if kind==b"??":
            untracked+=1
            if len(untracked_paths)<32:
                untracked_paths.append(text[:256])
        else:
            clean=False
            if len(changed)<32:
                changed.append(text[:256])
    if truncated:
        clean=False
    return clean,untracked,(changed+untracked_paths)[:32],untracked_paths


def safe_relative(text):
    if not text or len(text)>256 or text.startswith("/") or text.startswith("~") or "\\" in text or "\0" in text:
        return False
    return all(part and part not in (".","..") for part in text.split("/"))


def untracked_sizes(repo, paths):
    """lstat only. Symlinks are not followed and file bytes are not read."""
    files=[]
    for text in paths:
        size=None
        if safe_relative(text):
            try:
                size=repo.joinpath(*text.split("/")).lstat().st_size
            except OSError:
                size=None
        files.append({"path":text[:256],"bytes":size})
    return files


def working_tree(repo, generation):
    if type(generation) is not int or generation<1 or not repo.is_dir():
        return None
    head=git_bytes(repo,["rev-parse","--verify","HEAD"])
    if head is None or head[1]:
        return None
    sha=head[0].decode().strip()
    if not re.fullmatch(r"[0-9a-f]{40}",sha):
        return None
    status=git_bytes(repo,["status","--porcelain=v1","-z","--untracked-files=all","--ignore-submodules=dirty"])
    if status is None:
        return None
    clean,untracked,dirty,untracked_paths=parse_status(status[0],status[1])
    files=untracked_sizes(repo,untracked_paths)
    diff=tracked_diff(repo)
    if diff is None:
        # 状态已经证明干净或脏；差异命令失败时不要把整份上报丢掉，只标明差异没采到。
        return {"generation":generation,"headSha":sha,"clean":clean,"untrackedCount":untracked,
                "dirtyPaths":dirty,"untrackedFiles":files,"trackedDiff":None,"diffTruncated":False}
    return {"generation":generation,"headSha":sha,"clean":clean,"untrackedCount":untracked,
            "dirtyPaths":dirty,"untrackedFiles":files,"trackedDiff":diff[0],"diffTruncated":diff[1]}


def tracked_diff(repo):
    """Unified diff of tracked changes against HEAD. Untracked bytes stay on the node."""
    raw=git_bytes(repo,["-c","diff.external=","diff","--no-ext-diff","--no-textconv","--no-color","HEAD"],
                  limit=65536,ok=(0,1))
    if raw is None:
        return None
    payload,truncated=raw
    try:
        text=payload.decode("utf-8")
    except UnicodeDecodeError:
        text=payload.decode("utf-8","replace")
        truncated=True
    if len(text)>65536:
        text=text[:65536]
        truncated=True
    return text,truncated


def align_commit(repo, commit):
    """Move a clean host checkout to the recorded commit. Never discard local edits."""
    if commit is None:
        return "unchanged"
    if not isinstance(commit, str) or re.fullmatch(r"[0-9a-f]{40}", commit) is None:
        raise ValueError("invalid baseline commit")
    current=working_tree(repo, 1)
    if current is None:
        return "missing"
    if current["headSha"]==commit:
        return "unchanged"
    if not current["clean"] or current["untrackedCount"]!=0:
        return "dirty"
    checked=git_bytes(repo, ["checkout","--detach",commit])
    if checked is None:
        return "missing"
    after=working_tree(repo, 1)
    if after is None or after["headSha"]!=commit:
        return "missing"
    return "aligned"


def supervise(config):
    control=Control(config)
    instance=Instance(config)
    relay=Relay(instance.gateway,instance.runtime/"ide.sock")
    stop=threading.Event()
    for sig in (signal.SIGTERM,signal.SIGINT):
        signal.signal(sig,lambda *_:stop.set())
    attempted=None
    last_contact=time.monotonic()
    try:
        while not stop.is_set():
            try:
                desired,generation,commit=control.desired()
                last_contact=time.monotonic()
                aligned=align_commit(instance.repo,commit) if desired=="running" else "unchanged"
                if aligned=="aligned":
                    instance.stop()
                    attempted=None
                if desired=="sleeping":
                    instance.stop()
                    attempted=None
                    state="sleeping"
                elif desired=="observe":
                    state="running" if instance.ready() else "sleeping"
                elif aligned=="missing":
                    instance.stop()
                    attempted=None
                    state="failed"
                else:
                    if attempted!=generation:
                        instance.stop()
                        attempted=generation
                        try:
                            instance.start()
                        except (OSError,ValueError):
                            instance.stop()
                        if instance.proc is not None:
                            for _ in range(50):
                                if instance.ready() or instance.proc.poll() is not None or stop.wait(.2):
                                    break
                    state="running" if instance.ready() else "failed"
                control.call("observations",{"generation":generation,"state":state})
                tree=working_tree(instance.repo,generation)
                if tree is not None:
                    control.call("working-tree",tree)
            except error.HTTPError as failure:
                if failure.code in (401,403,404):
                    instance.stop()
                    attempted=None
            except (OSError,ValueError,RuntimeError):
                pass
            if time.monotonic()-last_contact>45:
                instance.stop()
                attempted=None
            stop.wait(2)
    finally:
        instance.stop()
        relay.stop()


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("config",type=Path)
    args=parser.parse_args()
    if os.geteuid()==0:
        parser.error("use a dedicated non-root workspace manager")
    config=json.loads(args.config.read_text())
    # This private lock is never mounted into the IDE.
    with Path(config["lock_file"]).open("a") as lock:
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        supervise(config)


if __name__=="__main__":
    main()
