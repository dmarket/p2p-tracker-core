package com.dmarket.p2p.headless.proxy

import com.dmarket.p2p.headless.node.nodeNet
import com.dmarket.p2p.tracker.net.STEAM_PROXY_UNREACHABLE_CODE
import com.dmarket.p2p.tracker.net.SteamProxy
import kotlin.js.Promise

@JsModule("node:dns")
private external val nodeDns: dynamic

/**
 * Test-only switch, absent from the public API and the SDK config: lets the tests' CONNECT stubs listen on 127.0.0.1,
 * which [openSteamTunnel] otherwise refuses as a proxy address. Production code never sets it.
 */
internal var allowLoopbackSteamProxy: Boolean = false

/** The one message every tunnel failure carries: not an errno, an HTTP status or an address, so no cause tells from another. */
internal const val STEAM_PROXY_UNREACHABLE_MESSAGE: String = "the Steam proxy is unreachable"

/**
 * Opens a raw TCP tunnel to `host:port` through [proxy]: a connection to the proxy, `CONNECT host:port`, and its
 * `2xx`. Resolves the Node socket, paused, past the proxy's answer and ready for TLS; rejects with an error coded
 * [STEAM_PROXY_UNREACHABLE_CODE] when the tunnel cannot be opened — a proxy address that is loopback, link-local or
 * a cloud's metadata endpoint, no connection to the proxy, no answer within [timeoutMs], or a `CONNECT` it refused. The only way
 * either Steam transport reaches Steam while a proxy is set: nothing here, or above it, ever falls back to a direct
 * connection.
 *
 * The proxy host is resolved here, once, at connect time, and the address that was resolved is the one dialled, so a
 * name cannot answer the check with one address and the connection with another.
 *
 * Every failure carries the one [STEAM_PROXY_UNREACHABLE_MESSAGE]: never the proxy's address or credentials, nor an
 * errno or the status the proxy answered, which would tell a caller the causes apart.
 */
internal fun openSteamTunnel(proxy: SteamProxy, host: String, port: Int, timeoutMs: Int = TUNNEL_TIMEOUT_MS): Promise<dynamic> = tunnel(
    nodeNet,
    nodeDns,
    proxy.dialHost,
    proxy.port,
    proxy.authorization(),
    host,
    port,
    timeoutMs,
    STEAM_PROXY_UNREACHABLE_CODE,
    STEAM_PROXY_UNREACHABLE_MESSAGE,
    allowLoopbackSteamProxy,
).unsafeCast<Promise<dynamic>>()

/** How long a tunnel may take to open, the proxy's answer included: under the prover's 15 s dial and the 30 s request. */
internal const val TUNNEL_TIMEOUT_MS: Int = 10_000

private val tunnel: dynamic = js(
    """
    (function (net, dns, proxyHost, proxyPort, authorization, host, port, timeoutMs, code, message, allowLoopback) {
      // The groups of an IPv6 address, or null for text that is not one.
      const groupsOf = (text) => {
        let rest = text.split('%')[0].toLowerCase();
        const tail = /(\d+)\.(\d+)\.(\d+)\.(\d+)$/.exec(rest);
        if (tail) {
          const [a, b, c, d] = tail.slice(1).map(Number);
          rest = rest.slice(0, tail.index) + ((a << 8) | b).toString(16) + ':' + ((c << 8) | d).toString(16);
        }
        const halves = rest.split('::');
        if (halves.length > 2) return null;
        const head = halves[0] ? halves[0].split(':') : [];
        const back = halves.length === 2 && halves[1] ? halves[1].split(':') : [];
        const fill = halves.length === 2 ? 8 - head.length - back.length : 0;
        if (fill < 0) return null;
        const groups = head.concat(Array(fill).fill('0'), back).map((group) => parseInt(group, 16));
        return groups.length === 8 && groups.every((group) => Number.isInteger(group)) ? groups : null;
      };
      // Loopback, link-local (most clouds' metadata addresses among them) and unspecified, either family, and the cloud
      // metadata addresses outside those ranges: Alibaba Cloud's 100.100.100.200 and Azure's host endpoint 168.63.129.16
      // (the rest of 100.64.0.0/10 is carrier-grade NAT and private overlays, where a proxy may well be). Unreadable text
      // is refused.
      const refused = (address) => {
        if (net.isIPv4(address)) {
          const [a, b] = address.split('.').map(Number);
          return a === 0 || a === 127 || (a === 169 && b === 254) || address === '100.100.100.200' || address === '168.63.129.16';
        }
        const g = groupsOf(address);
        if (g === null) return true;
        if (g.slice(0, 5).every((group) => group === 0) && g[5] === 0xffff) {
          return refused((g[6] >> 8) + '.' + (g[6] & 255) + '.' + (g[7] >> 8) + '.' + (g[7] & 255));
        }
        if (g.slice(0, 7).every((group) => group === 0) && (g[7] === 0 || g[7] === 1)) return true;
        if ((g[0] & 0xffc0) === 0xfe80) return true;
        return g[0] === 0xfd00 && g[1] === 0x0ec2 && g[7] === 0x254 && g.slice(2, 7).every((group) => group === 0);
      };
      return new Promise((resolve, reject) => {
        let settled = false;
        let socket = null;
        let head = Buffer.alloc(0);
        const finish = () => {
          settled = true;
          clearTimeout(timer);
          if (socket === null) return;
          socket.removeListener('error', onError);
          socket.removeListener('close', onClose);
          socket.removeListener('end', onClose);
          socket.removeListener('readable', onReadable);
        };
        const fail = () => {
          if (settled) return;
          finish();
          if (socket !== null) {
            // An error after this one has nobody to tell; without a listener Node would throw it.
            socket.on('error', () => {});
            socket.destroy();
          }
          const error = new Error(message);
          error.code = code;
          reject(error);
        };
        const timer = setTimeout(fail, timeoutMs);
        const onError = fail;
        const onClose = fail;
        if (typeof host !== 'string' || !/^[A-Za-z0-9.:\[\]-]+$/.test(host) || !(port > 0 && port < 65536)) {
          fail();
          return;
        }
        const target = (host.includes(':') && !host.startsWith('[') ? '[' + host + ']' : host) + ':' + port;
        const onReadable = () => {
          let chunk;
          while ((chunk = socket.read()) !== null) head = Buffer.concat([head, chunk]);
          const end = head.indexOf('\r\n\r\n');
          if (end < 0) {
            if (head.length > 16384) fail();
            return;
          }
          const match = /^HTTP\/1\.[01] (\d{3})/.exec(head.subarray(0, end).toString('latin1'));
          if (match === null) return fail();
          const status = Number(match[1]);
          if (status < 200 || status >= 300) return fail();
          // Before the client has spoken TLS nothing may come through the tunnel; bytes here are not Steam's.
          if (head.length > end + 4) return fail();
          finish();
          socket.pause();
          resolve(socket);
        };
        const dial = (address) => {
          if (settled) return;
          if (!allowLoopback && refused(address)) return fail();
          socket = net.connect({ host: address, port: proxyPort, noDelay: true, allowHalfOpen: true });
          socket.on('error', onError);
          socket.on('close', onClose);
          // Half-open sockets see the proxy's FIN as 'end' and no 'close': a proxy that hangs up must not wait out the timer.
          socket.on('end', onClose);
          socket.once('connect', () => {
            const lines = ['CONNECT ' + target + ' HTTP/1.1', 'Host: ' + target];
            if (authorization) lines.push('Proxy-Authorization: ' + authorization);
            socket.write(lines.join('\r\n') + '\r\n\r\n');
            socket.on('readable', onReadable);
          });
        };
        if (net.isIP(proxyHost)) dial(proxyHost);
        else dns.lookup(proxyHost, (error, address) => (error ? fail() : dial(address)));
      });
    })
    """,
)
