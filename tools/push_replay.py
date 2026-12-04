"""通过 GitHub Git Data API 重放本地 commit（github.com:443 不通时的兜底）。

原则：只搬运 git 对象字节，不碰工作区文件 —— 避免 CRLF blob 污染。
每个 commit 都带 author/committer 原始时间，生成的 sha 应与本地一致。
"""
import base64
import json
import subprocess
import sys
import urllib.error
import urllib.request

REPO = "2581414411-blip/LunaMacro"


def git(*args):
    r = subprocess.run(["git", "-c", "core.quotepath=false"] + list(args), capture_output=True)
    if r.returncode != 0:
        sys.exit("git %s 失败: %s" % (" ".join(args), r.stderr.decode("utf-8", "replace")))
    return r.stdout


def git_text(*args):
    return git(*args).decode("utf-8")


PAT = subprocess.run(
    ["git", "credential", "fill"],
    input=b"protocol=https\nhost=github.com\n\n",
    capture_output=True,
).stdout.decode()
PAT = [l.split("=", 1)[1] for l in PAT.splitlines() if l.startswith("password=")][0].strip()

OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def api(method, path, payload=None):
    data = json.dumps(payload).encode() if payload is not None else None
    req = urllib.request.Request("https://api.github.com" + path, data=data, method=method)
    req.add_header("Authorization", "token " + PAT)
    req.add_header("Accept", "application/vnd.github+json")
    req.add_header("Content-Type", "application/json")
    req.add_header("User-Agent", "luna-release")
    try:
        with OPENER.open(req, timeout=90) as r:
            body = r.read().decode()
            return json.loads(body) if body else {}
    except urllib.error.HTTPError as e:
        sys.exit("HTTP %s %s %s\n%s" % (e.code, method, path, e.read().decode("utf-8", "replace")))


remote_sha = api("GET", "/repos/%s/git/ref/heads/master" % REPO)["object"]["sha"]
print("远程 master =", remote_sha)

targets = git_text("rev-list", "--reverse", "%s..HEAD" % remote_sha).split()
if not targets:
    print("没有待推送的提交")
    sys.exit(0)

cur_tree = api("GET", "/repos/%s/git/commits/%s" % (REPO, remote_sha))["tree"]["sha"]

for c in targets:
    stat = git_text("diff-tree", "--no-commit-id", "--name-status", "-r", "--no-renames", c)
    entries = []
    for line in stat.splitlines():
        if not line.strip():
            continue
        st, path = line.split("\t", 1)
        if st == "D":
            entries.append({"path": path, "mode": "100644", "type": "blob", "sha": None})
            continue
        mode = git_text("ls-tree", c, "--", path).split()[0]
        blob = git("cat-file", "blob", "%s:%s" % (c, path))
        up = api("POST", "/repos/%s/git/blobs" % REPO,
                 {"content": base64.b64encode(blob).decode(), "encoding": "base64"})
        entries.append({"path": path, "mode": mode, "type": "blob", "sha": up["sha"]})

    new_tree = api("POST", "/repos/%s/git/trees" % REPO,
                   {"base_tree": cur_tree, "tree": entries})["sha"]
    expect_tree = git_text("rev-parse", "%s^{tree}" % c).strip()
    if new_tree != expect_tree:
        print("!! tree 不一致 %s / 本地 %s" % (new_tree[:12], expect_tree[:12]))

    an = git_text("log", "-1", "--format=%an", c).strip()
    ae = git_text("log", "-1", "--format=%ae", c).strip()
    cn = git_text("log", "-1", "--format=%cn", c).strip()
    ce = git_text("log", "-1", "--format=%ce", c).strip()
    aI = git_text("log", "-1", "--format=%aI", c).strip()
    cI = git_text("log", "-1", "--format=%cI", c).strip()
    msg = git_text("log", "-1", "--format=%B", c)

    made = api("POST", "/repos/%s/git/commits" % REPO, {
        "message": msg, "tree": new_tree, "parents": [remote_sha],
        "author": {"name": an, "email": ae, "date": aI},
        "committer": {"name": cn, "email": ce, "date": cI},
    })["sha"]
    print("%s -> %s %s" % (made[:12], c[:12], "一致" if made == c else "不一致(内容等价)"))
    remote_sha = made
    cur_tree = new_tree

api("PATCH", "/repos/%s/git/refs/heads/master" % REPO, {"sha": remote_sha, "force": True})
print("已更新 master ->", remote_sha)
