"""Protección de comandos y código: hacking, Linux, Python, redes, etc.

Dos niveles:
  1. Bloques completos de código/comandos (fuente monoespaciada o líneas con pinta de código)
     → no se tocan, quedan idénticos al original.
  2. Fragmentos dentro de párrafos (`nmap -sV 10.0.0.1`, /etc/passwd, --flags, URLs, print("x")…)
     → se enmascaran antes de traducir y se restauran (en fuente monoespaciada) después.
"""
from __future__ import annotations

import re

MS, ME = "\x01", "\x02"  # marcas de inicio/fin de span monoespaciado

COMMANDS = """
sudo su ls cd cp mv rm mkdir rmdir touch cat less more head tail grep egrep fgrep sed awk cut sort uniq wc find locate
which whereis man chmod chown chgrp ln tar gzip gunzip zip unzip bzip2 xz ps top htop kill killall pkill bg fg jobs
systemctl service journalctl dmesg mount umount df du free uname whoami id passwd useradd usermod userdel groupadd
apt apt-get dpkg yum dnf rpm pacman snap flatpak pip pip3 pipx npm npx yarn pnpm gem cargo go make cmake gcc g++ clang
git svn docker docker-compose podman kubectl helm terraform ansible vagrant ssh scp sftp rsync curl wget nc ncat netcat
telnet ftp ping traceroute tracert nslookup dig host whois ifconfig ip iwconfig route netstat ss arp iptables ufw nft
nmap masscan zmap nikto sqlmap hydra medusa john hashcat gobuster dirb dirbuster wfuzz ffuf feroxbuster wpscan enum4linux
smbclient smbmap crackmapexec evil-winrm impacket-psexec msfconsole msfvenom msfdb searchsploit metasploit
aircrack-ng airodump-ng aireplay-ng airmon-ng wifite reaver bettercap ettercap responder tcpdump wireshark tshark
burpsuite zaproxy openssl gpg steghide binwalk strings file xxd hexdump objdump gdb radare2 r2 ghidra strace ltrace
exiftool foremost volatility python python2 python3 ipython jupyter node perl ruby php java javac bash sh zsh fish
powershell pwsh cmd reg net netsh tasklist taskkill echo export source alias history crontab at nohup screen tmux vim
vi nano emacs base64 md5sum sha1sum sha256sum chroot setuid ldd nm readelf tee xargs env printenv
""".split()

_CMD_ALT = "|".join(sorted((re.escape(c) for c in COMMANDS), key=len, reverse=True))

# Detección de líneas de código para bloques completos
_PROMPT = re.compile(r"^\s*(?:\$|>>>|\.\.\.|[\w.-]+@[\w.-]+[:~#$]|root@|#!/)")
_PYSTART = re.compile(r"^\s*(?:import\s+\w|from\s+[\w.]+\s+import|def\s+\w+\(|class\s+\w+\s*[:(]|@\w+|if __name__)")
_CMDSTART = re.compile(rf"^\s*(?:sudo\s+)?(?:{_CMD_ALT})\b(?P<rest>.*)$")
_ARGLIKE = re.compile(r"\s(?:-{1,2}[A-Za-z]|\S*[/:@=*~|>]\S*)")
_SYMS = set("{}[]();=<>|&$\\/*_~^`")


def is_mono_span(span: dict) -> bool:
    return bool(span["flags"] & 8) or bool(
        re.search(r"mono|courier|consolas|menlo|typewriter|inconsolata|lucidaconsole|\bcode\b", span["font"], re.I)
    )


def is_code_line(line: str) -> bool:
    s = line.strip()
    if not s:
        return False
    if _PROMPT.match(s) or _PYSTART.match(s):
        return True
    m = _CMDSTART.match(s)
    if m:
        rest = m.group("rest")
        if not rest.strip() or _ARGLIKE.search(rest) or rest.strip().startswith(("-", "|", ">")):
            if len(s.split()) <= 12:
                return True
    if len(s) >= 6 and sum(c in _SYMS for c in s) / len(s) >= 0.15:
        return True
    return False


def is_code_block(lines: list[str], mono_ratio: float) -> bool:
    if mono_ratio > 0.6:
        return True
    nonempty = [l for l in lines if l.strip()]
    if not nonempty:
        return False
    return sum(is_code_line(l) for l in nonempty) / len(nonempty) >= 0.6


# ----------------------------------------------------------- enmascarado inline
PH_RE = re.compile(r"z\s*q\s*x\s*(\d+)\s*x\s*q\s*z", re.I)


def _inline_regex(extra: list[str] | None):
    parts = [
        r"`(?P<bt>[^`\n]+)`",
        r"(?:https?://|ftp://|www\.)[^\s<>\"']*[^\s<>\"'.,;:)!?]",
        r"[\w.+-]+@[\w-]+\.[\w.-]+\w",
        rf"(?<![\w/.-])(?:sudo\s+)?(?:{_CMD_ALT})\b(?:\s+(?:-{{1,2}}[A-Za-z][\w-]*(?:=\S+)?|[\w.~-]*[/:@=*|>][\w./:@~*%=|>-]*))+",
        r"\bCVE-\d{4}-\d{4,7}\b",
        r"\b\d{1,3}(?:\.\d{1,3}){3}(?:/\d{1,2})?(?::\d+)?\b",
        r"\$\{[^}\s]+\}|\$[A-Za-z_]\w*",
        r"\b[a-fA-F0-9]{32,}\b",
        r"\b[A-Za-z_][\w.]*\((?:[^()]|\([^()]*\))*\)",
        r"(?<![\w/])(?:~|\.{1,2})?/(?:[\w.@%+-]+/)*[\w.@%+-]+",
        r"(?<![\w-])--?[A-Za-z][\w-]{0,30}(?:=[^\s,;]+)?",
        r"\b[a-z][a-z0-9]*(?:_[a-z0-9]+)+\b",
    ]
    if extra:
        alt = "|".join(re.escape(t) for t in sorted(extra, key=len, reverse=True) if t.strip())
        if alt:
            parts.append(rf"(?<!\w)(?:{alt})(?!\w)")
    return re.compile("|".join(f"(?:{p})" for p in parts))


_CACHE_RE: dict = {}


def mask_text(text: str, extra: list[str] | None = None):
    """Devuelve (texto_con_marcadores, [originales])."""
    key = tuple(extra or ())
    rx = _CACHE_RE.get(key) or _CACHE_RE.setdefault(key, _inline_regex(list(key)))
    originals: list[str] = []

    def put(s: str) -> str:
        originals.append(s)
        return f"ZQX{len(originals) - 1}XQZ"

    text = re.sub(f"{ME}(\\s*){MS}", r"\1", text)

    def mono(m):
        inner = m.group(1)
        core = inner.strip()
        if not core:
            return inner
        lead = inner[: len(inner) - len(inner.lstrip())]
        trail = inner[len(inner.rstrip()):]
        return lead + put(core) + trail

    text = re.sub(f"{MS}(.*?){ME}", mono, text, flags=re.S)
    text = text.replace(MS, "").replace(ME, "")

    def inline(m):
        return put(m.group("bt") if m.groupdict().get("bt") else m.group(0))

    return rx.sub(inline, text), originals
