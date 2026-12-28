"""开机自启动（Windows 当前用户 Run 键）。

只写当前用户、只写一条 ``Elink`` 值；不碰系统级服务、不安装计划任务。
只修改与当前安装命令匹配的启动项。操作成功与否和实际开关状态分开返回。
"""

from __future__ import annotations

import os
import sys
from dataclasses import dataclass
from pathlib import Path

from .paths import bundle_dir

RUN_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"
VALUE_NAME = "Elink"


@dataclass(frozen=True)
class StartupResult:
    enabled: bool | None  # None 表示无法确认，不能用作已关闭。
    error: str = ""

    @property
    def success(self) -> bool:
        return self.enabled is not None and not self.error


def startup_command() -> str:
    """返回写入 Run 键的完整命令。"""
    executable = Path(sys.executable)
    if getattr(sys, "frozen", False):
        return f'"{executable}" --ui'
    main = bundle_dir() / "main.py"
    return f'"{executable}" "{main}" --ui'


def _winreg():
    if not sys.platform.startswith("win"):
        return None
    try:
        import winreg  # noqa: PLC0415 - 仅在 Windows 导入

        return winreg
    except ImportError:
        return None


def _query(winreg, key) -> StartupResult:
    try:
        value, kind = winreg.QueryValueEx(key, VALUE_NAME)
    except FileNotFoundError:
        return StartupResult(False)
    if kind != winreg.REG_SZ or str(value).strip().lower() != startup_command().strip().lower():
        return StartupResult(False, "开机自启动项已被其他安装或命令占用，未修改该项。")
    return StartupResult(True)


def read_state() -> StartupResult:
    winreg = _winreg()
    if winreg is None:
        return StartupResult(None, "开机自启动项不可用。")
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY, 0, winreg.KEY_QUERY_VALUE) as key:
            return _query(winreg, key)
    except FileNotFoundError:
        return StartupResult(False)
    except PermissionError:
        return StartupResult(None, "开机自启动状态读取失败：当前用户没有读取权限。")
    except OSError:
        return StartupResult(None, "开机自启动状态读取失败，无法确认当前状态。")


def is_enabled() -> bool | None:
    """仅查询开关；需要区分占用和读取错误的调用方使用 read_state。"""
    return read_state().enabled


def set_enabled(enabled: bool) -> StartupResult:
    """写入或删除后重新打开 Run 键验证；写操作失败时也尽量回读。"""
    winreg = _winreg()
    if winreg is None:
        return StartupResult(None, "开机自启动项不可用。")
    open_key = winreg.CreateKeyEx if enabled else winreg.OpenKey
    error = ""
    try:
        with open_key(
            winreg.HKEY_CURRENT_USER, RUN_KEY, 0, winreg.KEY_SET_VALUE | winreg.KEY_QUERY_VALUE
        ) as key:
            current = _query(winreg, key)
            if current.error or current.enabled == enabled:
                return current
            if enabled:
                winreg.SetValueEx(key, VALUE_NAME, 0, winreg.REG_SZ, startup_command())
            else:
                winreg.DeleteValue(key, VALUE_NAME)
    except FileNotFoundError:
        if enabled:
            error = "开机自启动设置失败：找不到当前用户的启动项。"
    except PermissionError:
        error = "开机自启动设置失败：当前用户没有修改权限。"
    except OSError:
        error = "开机自启动设置失败：无法修改当前用户的启动项。"
    actual = read_state()
    if actual.error:
        return actual
    if not error and actual.enabled != enabled:
        error = "开机自启动设置未生效，已显示实际状态。"
    return StartupResult(actual.enabled, error)


def supports_startup() -> bool:
    return os.name == "nt"
