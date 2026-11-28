# -*- coding: utf-8 -*-
"""
FurAgent 安卓端脚本元数据解析器（Chaquopy 模块）。

【为什么单独做成模块文件】
之前用 Kotlin 侧 builtins.callAttr("exec", compiled, globals) 执行一段
字符串代码，再 globals.get("__result__") 取结果。在 Chaquopy 上这条路
不可靠：exec 执行后 __result__ 取不到（返回空或不存在），导致所有脚本
都被判定为"解析失败"，表现为 create 成功但 list 为空。

改成真正的 Python 模块后，用 py.getModule("skill_parser").callAttr(...)
调用，返回值直接是 Python 对象，不依赖 exec 的命名空间行为。

【解析规则】
只取模块级 Assign 节点（NAME / DESCRIPTION / PARAMS / TIMEOUT / CONFIG），
用 ast.literal_eval 求值，绝不 exec 用户代码。
"""

import ast
import io
import json
import runpy
import sys
import time

# 脚本输出上限：与桌面 NativeSubprocess.MAX_OUTPUT 同口径。
# 旧实现直接把整份 stdout 拿进内存再交给 JSON 解析，超大输出会 OOM/ANR。
MAX_SCRIPT_OUTPUT = 2_000_000


class ScriptTimeout(Exception):
    """脚本执行超过 deadline，由 settrace 回调抛出，按超时返回而不是让线程空转。"""


class LimitedStringIO(io.StringIO):
    """带上限的 stdout/stderr 缓冲：超出部分截断，避免内存无限增长。"""

    def write(self, s):
        room = MAX_SCRIPT_OUTPUT - self.tell()
        if room <= 0:
            return len(s)
        if len(s) > room:
            s = s[:room] + "\n...[output truncated at %d chars]" % MAX_SCRIPT_OUTPUT
        return io.StringIO.write(self, s)


def reset_streams():
    """Java 强杀 worker 后调用：把全局 sys.stdin/stdout/stderr 复位到真实终端。"""
    sys.stdin = sys.__stdin__
    sys.stdout = sys.__stdout__
    sys.stderr = sys.__stderr__
    sys.settrace(None)
    return True


def deadline_trace(deadline):
    """sys.settrace 回调：每执行一行检查一次 deadline。

    安卓端 Chaquopy 进程内执行，Java Thread.interrupt 对 Python 代码无效；
    signal.signal 又必须在主线程注册。settrace 是当前线程局部的，
    由执行脚本的那个线程安装即可，能真正打断纯 Python 死循环。
    """
    def tracer(frame, event, arg):
        if event == "line" and time.monotonic() >= deadline:
            raise ScriptTimeout()
        return tracer
    return tracer


_META_KEYS = ("NAME", "DESCRIPTION", "PARAMS", "TIMEOUT", "CONFIG")


def run_api(script_path, stdin_json, timeout=60):
    """Run a FurAgent condition API script and return its stdout JSON envelope."""
    saved = (sys.stdin, sys.stdout, sys.stderr)
    deadline = time.monotonic() + max(1, int(timeout))
    sys.settrace(deadline_trace(deadline))
    try:
        sys.stdin = io.StringIO(stdin_json)
        out = LimitedStringIO()
        sys.stdout = out
        sys.stderr = out
        runpy.run_path(script_path, run_name="__main__")
        return json.dumps({"ok": True, "stdout": out.getvalue()}, ensure_ascii=False)
    except ScriptTimeout:
        return json.dumps(
            {"ok": False, "error": "TIMEOUT: api script exceeded %ss" % timeout},
            ensure_ascii=False,
        )
    except Exception as exc:
        return json.dumps({"ok": False, "error": str(exc)}, ensure_ascii=False)
    finally:
        sys.settrace(None)
        sys.stdin, sys.stdout, sys.stderr = saved


def parse_meta(path):
    """
    解析脚本文件头部的元数据。

    :param path: .py 文件绝对路径
    :return: JSON 字符串 {"ok": true, "meta": {...}}
             或 {"ok": false, "error": "..."}
    """
    try:
        with open(path, "r", encoding="utf-8") as f:
            src = f.read()
    except Exception as e:
        return json.dumps(
            {"ok": False, "error": "读取失败 %s: %s" % (type(e).__name__, e)},
            ensure_ascii=False,
        )

    try:
        tree = ast.parse(src)
    except Exception as e:
        return json.dumps(
            {"ok": False, "error": "语法错误 %s: %s" % (type(e).__name__, e)},
            ensure_ascii=False,
        )

    meta = {}
    for node in tree.body:
        if not isinstance(node, ast.Assign):
            continue
        for t in node.targets:
            if not isinstance(t, ast.Name):
                continue
            if t.id not in _META_KEYS:
                continue
            try:
                meta[t.id] = ast.literal_eval(node.value)
            except Exception:
                # 单个元数据求值失败不影响其它字段
                pass

    try:
        return json.dumps({"ok": True, "meta": meta}, ensure_ascii=False)
    except Exception as e:
        return json.dumps(
            {"ok": False, "error": "序列化失败 %s: %s" % (type(e).__name__, e)},
            ensure_ascii=False,
        )


def run_script(script_path, stdin_json, cfg_json, timeout=60):
    """
    执行脚本，模拟 stdin/stdout。

    :param script_path: .py 文件绝对路径
    :param stdin_json: 传给脚本的 JSON 参数（一行字符串）
    :param cfg_json: 配置 JSON 字符串，空串表示无配置
    :return: JSON 字符串 {"ok": bool, "stdout": str, "stderr": str, "error": str}
    """
    import io
    import os
    import sys
    import runpy
    import traceback

    old_stdin, old_stdout, old_stderr = sys.stdin, sys.stdout, sys.stderr
    out_buf = LimitedStringIO()
    err_buf = LimitedStringIO()
    ok = True
    error = ""
    deadline = time.monotonic() + max(1, int(timeout))
    sys.settrace(deadline_trace(deadline))

    try:
        # 模拟 stdin：预置一行 JSON 参数
        sys.stdin = io.StringIO(stdin_json + "\n")
        sys.stdout = out_buf
        sys.stderr = err_buf

        # 注入配置到环境变量（与桌面端一致）
        if cfg_json:
            os.environ["FURAGENT_SKILL_CONFIG"] = cfg_json

        runpy.run_path(script_path, run_name="__main__")
    except ScriptTimeout:
        ok = False
        error = "TIMEOUT: script exceeded %ss and was interrupted" % timeout
    except SystemExit:
        # 脚本主动 sys.exit() 不算错误
        pass
    except Exception as e:
        ok = False
        error = "%s: %s" % (type(e).__name__, e)
        err_buf.write(traceback.format_exc())
    finally:
        sys.settrace(None)
        sys.stdin, sys.stdout, sys.stderr = old_stdin, old_stdout, old_stderr

    return json.dumps(
        {
            "ok": ok,
            "stdout": out_buf.getvalue(),
            "stderr": err_buf.getvalue(),
            "error": error,
        },
        ensure_ascii=False,
    )


def exec_code(code, stdin_json, work_dir, timeout=60):
    """
    临时执行一段 Python 代码（不落盘），模拟 stdin/stdout。

    与 run_script 的区别：代码来自字符串而不是文件，用于「临时算一下」
    「验证一段逻辑」这类一次性需求，不污染 scripts/ 目录。

    :param code: 要执行的 Python 源码
    :param stdin_json: 传给代码的 JSON 参数（一行字符串，可为空）
    :param work_dir: 工作目录（代码里 open() 相对路径的基准），空串表示不改
    :param timeout: 超时秒数；由 settrace 在脚本内打断，不再只靠 Java 侧软超时
    :return: JSON 字符串 {"ok": bool, "stdout": str, "stderr": str, "error": str}
    """
    import io
    import os
    import sys
    import traceback

    old_stdin, old_stdout, old_stderr = sys.stdin, sys.stdout, sys.stderr
    old_cwd = None
    out_buf = LimitedStringIO()
    err_buf = LimitedStringIO()
    ok = True
    error = ""
    deadline = time.monotonic() + max(1, int(timeout))
    sys.settrace(deadline_trace(deadline))

    try:
        sys.stdin = io.StringIO((stdin_json or "") + "\n")
        sys.stdout = out_buf
        sys.stderr = err_buf

        if work_dir:
            try:
                old_cwd = os.getcwd()
                os.chdir(work_dir)
            except Exception:
                old_cwd = None

        # 用 __main__ 命名空间执行，脚本里 if __name__ == "__main__" 能生效
        globs = {"__name__": "__main__", "__file__": "<exec>"}
        exec(compile(code, "<exec>", "exec"), globs)
    except ScriptTimeout:
        ok = False
        error = "TIMEOUT: code exceeded %ss and was interrupted" % timeout
    except SystemExit:
        pass
    except Exception as e:
        ok = False
        error = "%s: %s" % (type(e).__name__, e)
        err_buf.write(traceback.format_exc())
    finally:
        sys.settrace(None)
        if old_cwd is not None:
            try:
                os.chdir(old_cwd)
            except Exception:
                pass
        sys.stdin, sys.stdout, sys.stderr = old_stdin, old_stdout, old_stderr

    return json.dumps(
        {
            "ok": ok,
            "stdout": out_buf.getvalue(),
            "stderr": err_buf.getvalue(),
            "error": error,
        },
        ensure_ascii=False,
    )
