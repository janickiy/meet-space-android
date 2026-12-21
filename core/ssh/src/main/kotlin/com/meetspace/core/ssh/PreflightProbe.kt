package com.meetspace.core.ssh

/** Fixed read-only probe. No user-supplied shell program, sudo password, package install or config read. */
object PreflightProbe {
    fun command(domain: String, host: String): String {
        val request = SshInputValidator.validate(host, "22", "probe", domain)
        fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"
        return "LC_ALL=C sh -s -- ${quote(request.domain)} ${quote(request.endpoint.host)}"
    }

    val script: String = """
        emit() { printf 'MSPF1\t%s\t%s\n' "${'$'}1" "${'$'}2"; }
        limited() { if command -v timeout >/dev/null 2>&1; then timeout 4 "${'$'}@"; else return 125; fi; }
        domain=${'$'}1
        ssh_host=${'$'}2
        emit protocol 1
        emit kernel "${'$'}(uname -s 2>/dev/null || printf unknown)"
        emit arch "${'$'}(uname -m 2>/dev/null || printf unknown)"
        if [ -r /etc/os-release ]; then
          emit distro "${'$'}(awk -F= '/^ID=/{gsub(/"/,"",${'$'}2); print ${'$'}2; exit}' /etc/os-release)"
          emit distro_version "${'$'}(awk -F= '/^VERSION_ID=/{gsub(/"/,"",${'$'}2); print ${'$'}2; exit}' /etc/os-release)"
        else emit distro unknown; emit distro_version unknown; fi
        emit cpu "${'$'}(getconf _NPROCESSORS_ONLN 2>/dev/null || printf unknown)"
        emit ram_kib "${'$'}(awk '/^MemTotal:/{print ${'$'}2; exit}' /proc/meminfo 2>/dev/null)"
        emit disk_kib "${'$'}(df -Pk / 2>/dev/null | awk 'NR==2 {print ${'$'}4}')"
        uid=${'$'}(id -u 2>/dev/null)
        emit uid "${'$'}uid"
        if [ "${'$'}uid" = 0 ]; then access=root
        elif command -v sudo >/dev/null 2>&1 && limited sudo -n true >/dev/null 2>&1; then access=noninteractive
        else access=unavailable; fi
        emit sudo "${'$'}access"
        if command -v docker >/dev/null 2>&1; then
          emit docker "${'$'}(limited docker --version 2>/dev/null | awk '{gsub(/,/,"",${'$'}3); print ${'$'}3; exit}')"
          if limited docker info --format '{{.ServerVersion}}' >/dev/null 2>&1; then emit docker_access yes; else emit docker_access no; fi
          compose=${'$'}(limited docker compose version --short 2>/dev/null)
          if [ -n "${'$'}compose" ]; then emit compose "${'$'}compose"; else emit compose missing; fi
          if limited docker ps -a --format '{{.Names}}' 2>/dev/null | grep -Eiq '(meetspace|meetrix|meeting)'; then emit existing_containers yes; else emit existing_containers unknown; fi
        else emit docker missing; emit docker_access unknown; emit compose missing; emit existing_containers unknown; fi
        if [ -d /opt/meetrix ] || [ -d /etc/meetrix ] || [ -d /opt/meetspace ] || [ -d /etc/meetspace ]; then emit existing_paths yes; else emit existing_paths no; fi
        tcp_rows=''
        udp_ports=''
        docker_rows=''
        nginx_active=no
        if command -v ss >/dev/null 2>&1 && tcp_rows=${'$'}(limited ss -H -ltnp 2>/dev/null) && udp_rows=${'$'}(limited ss -H -lun 2>/dev/null); then
          emit ports_known yes
          if [ "${'$'}access" = noninteractive ]; then
            privileged_rows=${'$'}(limited sudo -n ss -H -ltnp 2>/dev/null) && tcp_rows="${'$'}privileged_rows"
          fi
          udp_ports=${'$'}(printf '%s\n' "${'$'}udp_rows" | awk '{p=${'$'}4; sub(/^.*:/,"",p); if(p ~ /^[0-9]+${'$'}/) print p}')
          if limited systemctl is-active --quiet nginx 2>/dev/null; then nginx_active=yes; fi
          if command -v docker >/dev/null 2>&1; then
            docker_rows=${'$'}(limited docker --host unix:///var/run/docker.sock ps --format '{{.Names}} {{.Ports}}' 2>/dev/null) ||
              if [ "${'$'}access" = noninteractive ]; then
                docker_rows=${'$'}(limited sudo -n docker --host unix:///var/run/docker.sock ps --format '{{.Names}} {{.Ports}}' 2>/dev/null) || docker_rows=''
              else docker_rows=''; fi
          fi
        else emit ports_known no; fi

        # Docker may publish through NAT without docker-proxy. Match the host side only.
        # Return bounded, distinct names for web listeners, never PIDs or arguments.
        printf '%s\n' "${'$'}docker_rows" '--ss--' "${'$'}tcp_rows" | awk -v active="${'$'}nginx_active" '
          function owner(p, name) {
            busy[p]=1
            if (p!=80 && p!=443) return
            if (name!="nginx") foreign[p]=1
            if (name=="" || (name=="docker-proxy" && docker[p]) || seen[p,name]++ || count[p]>=4) return
            owners[p]=owners[p] (count[p]++ ? "," : "") name
          }
          function label(name) {
            return name ~ /^[a-zA-Z0-9][a-zA-Z0-9_.+-]*${'$'}/ && length(name)<=63 ? name : ""
          }
          function emit_tcp(p) {
            print "MSPF1\ttcp_" p "\t" (busy[p] ? "busy" : "free")
            if (p==80 || p==443) print "MSPF1\ttcp_" p "_owner\t" owners[p]
          }
          BEGIN { total=split("80 443 3478 5349 50010 19080", checked, " ") }
          ${'$'}0=="--ss--" { sockets=1; next }
          !sockets {
            for (i=2; i<=NF; i++) {
              port=${'$'}i
              if (port !~ /:[0-9]+(-[0-9]+)?->[0-9]+(-[0-9]+)?\/tcp,?${'$'}/) continue
              sub(/^.*:/, "", port); sub(/->.*/, "", port)
              last=split(port, limits, "-")
              for (k in checked) {
                p=checked[k]
                if (p+0 < limits[1]+0 || p+0 > limits[last]+0) continue
                if (label(${'$'}1)) docker[p]=1
                owner(p, label(${'$'}1) ? "docker:" ${'$'}1 : "docker-proxy")
              }
            }
            next
          }
          {
            port=${'$'}4; sub(/^.*:/,"",port)
            if (port !~ /^[0-9]+${'$'}/) next
            busy[port]=1
            if (port!=80 && port!=443) next
            n=split(${'$'}0, parts, /"/)
            if (n<3) foreign[port]=1
            for (i=2; i<n; i+=2) owner(port, parts[i+1] ~ /^,pid=[0-9]+,/ ? label(parts[i]) : "")
          }
          END {
            shared=active=="yes" && (busy[80] || busy[443]) && !foreign[80] && !foreign[443]
            print "MSPF1\tnginx_shared\t" (shared ? "yes" : "no")
            print "MSPF1\tnginx_http\t" (active=="yes" && busy[80] && !foreign[80] ? "yes" : "no")
            for (k=1; k<=total; k++) emit_tcp(checked[k])
          }'
        for p in 3478 50010; do
          if printf '%s\n' "${'$'}udp_ports" | grep -qx "${'$'}p"; then emit "udp_${'$'}p" busy; else emit "udp_${'$'}p" free; fi
        done
        emit udp_relay_busy "${'$'}(printf '%s\n' "${'$'}udp_ports" | awk '${'$'}1 >= 49160 && ${'$'}1 <= 49259 {n++} END {print n+0}')"
        if command -v getent >/dev/null 2>&1; then
          emit dns_domain "${'$'}(limited getent ahosts "${'$'}domain" 2>/dev/null | awk '{print ${'$'}1}' | sort -u | head -8 | paste -sd, -)"
          emit dns_ssh "${'$'}(limited getent ahosts "${'$'}ssh_host" 2>/dev/null | awk '{print ${'$'}1}' | sort -u | head -8 | paste -sd, -)"
        else emit dns_domain unknown; emit dns_ssh unknown; fi
        if command -v ufw >/dev/null 2>&1 && limited ufw status 2>/dev/null | grep -q '^Status: active'; then emit firewall ufw_active
        elif command -v nft >/dev/null 2>&1 && limited nft list ruleset >/dev/null 2>&1; then emit firewall nft_readable
        else emit firewall unknown; fi
        emit complete 1
    """.trimIndent() + "\n"
}
