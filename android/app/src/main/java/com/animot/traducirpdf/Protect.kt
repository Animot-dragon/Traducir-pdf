package com.animot.traducirpdf

/** Protección de comandos y código (Linux, Python, hacking…). Port de protect.py. */
object Protect {
    const val MS = '\u0001'
    const val ME = '\u0002'
    /** Prefijo de un marcador de glosario: se escribe con la fuente normal (no monoespaciada) y con su traducción. */
    const val GL = '\u0003'

    /** Glosario propio: término → traducción fija. Sin distinguir mayúsculas; respeta la mayúscula inicial. */
    class Glossary private constructor(val rx: Regex, private val map: Map<String, String>) {
        fun replacement(found: String): String {
            val r = map[found.lowercase()] ?: found
            return if (found.firstOrNull()?.isUpperCase() == true && r.firstOrNull()?.isLowerCase() == true)
                r.replaceFirstChar { it.uppercase() } else r
        }

        companion object {
            fun of(entries: List<Pair<String, String>>): Glossary? {
                val m = LinkedHashMap<String, String>()
                for ((k, v) in entries) {
                    val key = k.trim()
                    if (key.isNotEmpty()) m[key.lowercase()] = v.trim().ifEmpty { key }
                }
                if (m.isEmpty()) return null
                val alt = m.keys.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
                return Glossary(Regex("(?<![\\p{L}\\p{N}_])(?:$alt)(?![\\p{L}\\p{N}_])", RegexOption.IGNORE_CASE), m)
            }
        }
    }

    /** "término = traducción" (también con ->, =>, → o tabulación). Sin separador: el término no se traduce. */
    fun parseGlossary(lines: List<String>): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            var best = -1
            var len = 0
            for (sep in listOf("=>", "->", "→", "=", "\t")) {
                val i = line.indexOf(sep)
                if (i > 0 && (best < 0 || i < best)) { best = i; len = sep.length }
            }
            if (best < 0) out.add(line to line)
            else out.add(line.substring(0, best).trim() to line.substring(best + len).trim())
        }
        return out
    }

    private val COMMANDS = """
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
""".trim().split(Regex("\\s+"))

    private val cmdAlt = COMMANDS.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }

    private val PROMPT = Regex("^\\s*(?:\\$|>>>|\\.\\.\\.|[\\w.-]+@[\\w.-]+[:~#\\$]|root@|#!/)")
    private val PYSTART = Regex("^\\s*(?:import\\s+\\w|from\\s+[\\w.]+\\s+import|def\\s+\\w+\\(|class\\s+\\w+\\s*[:(]|@\\w+|if __name__)")
    private val CMDSTART = Regex("^\\s*(?:sudo\\s+)?(?:$cmdAlt)\\b(.*)$")
    private val ARGLIKE = Regex("\\s(?:-{1,2}[A-Za-z]|\\S*[/:@=*~|>]\\S*)")
    private val SYMS = "{}[]();=<>|&\$\\/*_~^`".toSet()
    private val MONO_NAME = Regex("(?i)mono|courier|consolas|menlo|typewriter|inconsolata|lucidaconsole|\\bcode\\b")

    val PH = Regex("(?i)z\\s*q\\s*x\\s*(\\d+)\\s*x\\s*q\\s*z")

    fun isMonoFont(name: String?, fixedPitch: Boolean): Boolean =
        fixedPitch || (name != null && MONO_NAME.containsMatchIn(name))

    fun isCodeLine(line: String): Boolean {
        val s = line.trim()
        if (s.isEmpty()) return false
        if (PROMPT.containsMatchIn(s) || PYSTART.containsMatchIn(s)) return true
        val m = CMDSTART.find(s)
        if (m != null) {
            val rest = m.groupValues[1]
            if (rest.isBlank() || ARGLIKE.containsMatchIn(rest) || rest.trim().startsWith("-") ||
                rest.trim().startsWith("|") || rest.trim().startsWith(">")
            ) {
                if (s.split(Regex("\\s+")).size <= 12) return true
            }
        }
        if (s.length >= 6 && s.count { it in SYMS }.toFloat() / s.length >= 0.15f) return true
        return false
    }

    fun isCodeBlock(lines: List<String>, monoRatio: Float): Boolean {
        if (monoRatio > 0.6f) return true
        val ne = lines.filter { it.isNotBlank() }
        if (ne.isEmpty()) return false
        return ne.count { isCodeLine(it) }.toFloat() / ne.size >= 0.6f
    }

    private val rxCache = HashMap<List<String>, Regex>()

    private fun inlineRegex(extra: List<String>): Regex = rxCache.getOrPut(extra) {
        val parts = ArrayList<String>()
        parts += "`([^`\\n]+)`"
        parts += "(?:https?://|ftp://|www\\.)[^\\s<>\"']*[^\\s<>\"'.,;:)!?]"
        parts += "[\\w.+-]+@[\\w-]+\\.[\\w.-]*\\w"
        parts += "(?<![\\w/.-])(?:sudo\\s+)?(?:$cmdAlt)\\b(?:\\s+(?:-{1,2}[A-Za-z][\\w-]*(?:=\\S+)?|[\\w.~-]*[/:@=*|>][\\w./:@~*%=|>-]*))+"
        parts += "\\bCVE-\\d{4}-\\d{4,7}\\b"
        parts += "\\b\\d{1,3}(?:\\.\\d{1,3}){3}(?:/\\d{1,2})?(?::\\d+)?\\b"
        parts += "\\$\\{[^}\\s]+\\}|\\$[A-Za-z_]\\w*"
        parts += "\\b[a-fA-F0-9]{32,}\\b"
        parts += "\\b[A-Za-z_][\\w.]*\\((?:[^()]|\\([^()]*\\))*\\)"
        parts += "(?<![\\w/])(?:~|\\.{1,2})?/(?:[\\w.@%+-]+/)*[\\w.@%+-]+"
        parts += "(?<![\\w-])--?[A-Za-z][\\w-]{0,30}(?:=[^\\s,;]+)?"
        parts += "\\b[a-z][a-z0-9]*(?:_[a-z0-9]+)+\\b"
        val terms = extra.filter { it.isNotBlank() }.sortedByDescending { it.length }
        if (terms.isNotEmpty()) parts += "(?<!\\w)(?:" + terms.joinToString("|") { Regex.escape(it) } + ")(?!\\w)"
        Regex(parts.joinToString("|") { "(?:$it)" })
    }

    /** Devuelve (texto con marcadores, originales). */
    fun maskText(text: String, extra: List<String>, gloss: Glossary? = null, inline: Boolean = true): Pair<String, List<String>> {
        val originals = ArrayList<String>()
        fun put(s: String): String {
            originals.add(s)
            return "ZQX${originals.size - 1}XQZ"
        }
        var t = Regex("$ME(\\s*)$MS").replace(text, "$1")
        t = Regex("$MS(.*?)$ME", RegexOption.DOT_MATCHES_ALL).replace(t) { m ->
            val inner = m.groupValues[1]
            val core = inner.trim()
            if (core.isEmpty()) inner
            else inner.substring(0, inner.length - inner.trimStart().length) + put(core) +
                inner.substring(inner.trimEnd().length)
        }
        t = t.replace(MS.toString(), "").replace(ME.toString(), "")
        if (gloss != null) t = gloss.rx.replace(t) { m -> put(GL + gloss.replacement(m.value)) }
        if (inline) {
            t = inlineRegex(extra).replace(t) { m ->
                put(if (m.groups[1] != null) m.groupValues[1] else m.value)
            }
        }
        return t to originals
    }
}
