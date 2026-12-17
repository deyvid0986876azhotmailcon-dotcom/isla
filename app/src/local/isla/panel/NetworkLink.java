// SPDX-License-Identifier: GPL-3.0-or-later

package local.isla.panel;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.os.Build;
import android.util.Log;

import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Publishes active IPv4 prefixes, next-hop gateways, and DNS servers across both the underlying
 * default network and any active TUN VPN or 464XLAT CLAT link, which an app UID cannot read from
 * Linux's routing tables. Keeps one subscription across panel reconnections and activity recreation.
 */
final class NetworkLink extends ConnectivityManager.NetworkCallback {
    private static NetworkLink current;
    private final ConnectivityManager cm;
    private final File file;
    private final File lockFile;
    private RandomAccessFile lockRaf;
    private FileLock publisherLock;
    private Network defaultNetwork;
    private final LinkedHashSet<Network> vpnNetworks = new LinkedHashSet<>();

    private final ConnectivityManager.NetworkCallback vpnCallback = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) {
            synchronized (NetworkLink.class) {
                if (current != NetworkLink.this) return;
                vpnNetworks.add(network);
                refreshAll();
            }
        }

        @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
            synchronized (NetworkLink.class) {
                if (current != NetworkLink.this) return;
                vpnNetworks.add(network);
                refreshAll();
            }
        }

        @Override public void onLost(Network network) {
            synchronized (NetworkLink.class) {
                if (current != NetworkLink.this) return;
                vpnNetworks.remove(network);
                refreshAll();
            }
        }
    };

    private NetworkLink(ConnectivityManager cm, File home) {
        this.cm = cm;
        this.file = new File(home, "network-v4");
        this.lockFile = new File(home, "network-dns.lock");
    }

    private void acquireLock() {
        try {
            lockRaf = new RandomAccessFile(lockFile, "rw");
            FileChannel ch = lockRaf.getChannel();
            publisherLock = ch.tryLock();
            if (publisherLock == null) {
                releaseLock();
                Log.w("iDroid", "Cannot lock network-dns.lock: already held");
            }
        } catch (IOException | RuntimeException e) {
            releaseLock();
            Log.w("iDroid", "Cannot lock network-dns.lock", e);
        }
    }

    private void releaseLock() {
        if (publisherLock != null) {
            try { publisherLock.release(); } catch (IOException | RuntimeException ignored) { }
            publisherLock = null;
        }
        if (lockRaf != null) {
            try { lockRaf.close(); } catch (IOException ignored) { }
            lockRaf = null;
        }
    }

    static synchronized void start(Context context, File home) {
        ConnectivityManager cm = context.getApplicationContext().getSystemService(ConnectivityManager.class);
        if (cm == null || (current != null && current.file.getParentFile().equals(home))) return;
        try {
            if (current != null) {
                try { cm.unregisterNetworkCallback(current); } catch (RuntimeException ignored) { }
                try { cm.unregisterNetworkCallback(current.vpnCallback); } catch (RuntimeException ignored) { }
                current.releaseLock();
            }
            current = new NetworkLink(cm, home);
            current.defaultNetwork = cm.getActiveNetwork();
            cm.registerDefaultNetworkCallback(current);
            NetworkRequest vpnReq = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build();
            cm.registerNetworkCallback(vpnReq, current.vpnCallback);
            current.refreshAll();
            current.acquireLock();
        } catch (RuntimeException e) {
            if (current != null) {
                try { cm.unregisterNetworkCallback(current); } catch (RuntimeException ignored) { }
                try { cm.unregisterNetworkCallback(current.vpnCallback); } catch (RuntimeException ignored) { }
                current.releaseLock();
            }
            current = null;
            Log.w("iDroid", "Default network unavailable", e);
        }
    }

    @Override public void onAvailable(Network network) {
        synchronized (NetworkLink.class) {
            if (current != this) return;
            defaultNetwork = network;
            refreshAll();
        }
    }

    @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
        synchronized (NetworkLink.class) {
            if (current != this) return;
            defaultNetwork = network;
            refreshAll();
        }
    }

    @Override public void onLost(Network network) {
        synchronized (NetworkLink.class) {
            if (current != this) return;
            if (network.equals(defaultNetwork)) defaultNetwork = null;
            refreshAll();
        }
    }

    private static boolean isUsableRoute(RouteInfo r) {
        return Build.VERSION.SDK_INT < 33 || r.getType() == RouteInfo.RTN_UNICAST;
    }

    // True when lp carries a usable IPv4 default route (0.0.0.0/0) or the standard split-default
    // pair (0.0.0.0/1 + 128.0.0.0/1) covering the entire IPv4 address space.
    private static boolean hasFullV4Default(LinkProperties lp) {
        if (lp == null) return false;
        boolean lowHalf = false;
        boolean highHalf = false;
        for (RouteInfo r : lp.getRoutes()) {
            if (!isUsableRoute(r)) continue;
            if (!(r.getDestination().getAddress() instanceof Inet4Address)) continue;
            if (r.isDefaultRoute()) return true;
            if (r.getDestination().getPrefixLength() == 1) {
                int first = r.getDestination().getAddress().getAddress()[0] & 0xff;
                if (first == 0) lowHalf = true;
                else if (first == 128) highHalf = true;
                if (lowHalf && highHalf) return true;
            }
        }
        return false;
    }

    private List<LinkProperties> collectOrderedLinkProperties() {
        List<LinkProperties> out = new ArrayList<>();
        LinkedHashSet<Network> seen = new LinkedHashSet<>();
        // Active full-tunnel IPv4 VPNs take precedence over the underlying physical default
        // network so TUN addresses and VPN-scoped DNS resolvers lead without leaking to IMS/MMS.
        // Only record a VPN in seen when accepted, so an unpromoted split-tunnel VPN that is also
        // Android's defaultNetwork is still retained by the default-network branch below.
        for (Network vpn : vpnNetworks) {
            if (vpn == null || seen.contains(vpn)) continue;
            try {
                LinkProperties lp = cm.getLinkProperties(vpn);
                if (hasFullV4Default(lp)) {
                    seen.add(vpn);
                    out.add(lp);
                }
            } catch (RuntimeException ignored) {
            }
        }
        Network def = defaultNetwork;
        if (def == null) {
            try { def = cm.getActiveNetwork(); } catch (RuntimeException ignored) { }
        }
        if (def != null && !seen.contains(def)) {
            try {
                LinkProperties lp = cm.getLinkProperties(def);
                if (lp != null) {
                    seen.add(def);
                    out.add(lp);
                }
            } catch (RuntimeException ignored) {
            }
        }
        return out;
    }

    // Select the default gateway for a LinkProperties that already satisfies hasFullV4Default().
    // Prefer an explicit usable IPv4 /0 default route (including a zero gateway for a direct
    // route) so a preceding /1 split-default route cannot override it; fall back to /1 routes
    // only when no explicit /0 default route is present.
    static byte[] selectDefaultGateway(List<RouteInfo> routes) {
        byte[] halfGateway = null;
        for (RouteInfo r : routes) {
            if (!isUsableRoute(r)) continue;
            if (!(r.getDestination().getAddress() instanceof Inet4Address)) continue;
            if (r.isDefaultRoute()) {
                if (r.getGateway() instanceof Inet4Address && !r.getGateway().isAnyLocalAddress()) {
                    return r.getGateway().getAddress();
                }
                return new byte[4];
            }
            if (halfGateway == null && r.getDestination().getPrefixLength() == 1) {
                int first = r.getDestination().getAddress().getAddress()[0] & 0xff;
                if ((first == 0 || first == 128)
                        && r.getGateway() instanceof Inet4Address
                        && !r.getGateway().isAnyLocalAddress()) {
                    halfGateway = r.getGateway().getAddress();
                }
            }
        }
        return halfGateway != null ? halfGateway : new byte[4];
    }

    // One 16-byte record per IPv4 address (address, mask, gateway, has_default in network byte order).
    private void refreshAll() {
        List<LinkProperties> allProps = collectOrderedLinkProperties();
        File tmp = new File(file.getParentFile(), "network-v4.tmp");
        try {
            LinkedHashSet<Integer> writtenAddrs = new LinkedHashSet<>();
            try (DataOutputStream out = new DataOutputStream(new FileOutputStream(tmp))) {
                for (LinkProperties properties : allProps) {
                    boolean hasDefault = hasFullV4Default(properties);
                    byte[] gateway = hasDefault ? selectDefaultGateway(properties.getRoutes()) : new byte[4];
                    for (LinkAddress a : properties.getLinkAddresses()) {
                        if (!(a.getAddress() instanceof Inet4Address)) continue;
                        byte[] addrBytes = a.getAddress().getAddress();
                        int ipInt = ((addrBytes[0] & 0xff) << 24) | ((addrBytes[1] & 0xff) << 16)
                                | ((addrBytes[2] & 0xff) << 8) | (addrBytes[3] & 0xff);
                        if (ipInt == 0 || !writtenAddrs.add(ipInt)) continue;
                        int prefix = a.getPrefixLength();
                        int mask = prefix <= 0 ? 0 : -1 << (32 - prefix);
                        out.write(addrBytes);
                        out.writeInt(mask);
                        out.write(gateway);
                        out.writeInt(hasDefault ? 1 : 0);
                    }
                }
            }
            writeDns(allProps);
            if (!tmp.renameTo(file)) throw new IOException("Cannot publish IPv4 routes");
            WifiLink.refresh();
        } catch (IOException e) {
            tmp.delete();
            file.delete();
            // No routes were published, so no DNS servers of this network either:
            // clear the previous network's list rather than leave it stale.
            writeDns(null);
            Log.w("iDroid", "Cannot update network-v4", e);
        }
    }

    // Active DNS servers, one per line (IPv4 servers first so carrier IPv6 resolvers do not
    // crowd them out), for the kernel's UDP resolver fallback and idroid-dns's ServerAddresses.
    // Publishes an empty list when strict or active opportunistic Private DNS is enabled.
    private void writeDns(List<LinkProperties> allProps) {
        File dns = new File(file.getParentFile(), "network-dns");
        File tmp = new File(file.getParentFile(), "network-dns.tmp");
        try {
            try (DataOutputStream out = new DataOutputStream(new FileOutputStream(tmp))) {
                if (allProps != null && !allProps.isEmpty()) {
                    LinkProperties primary = allProps.get(0);
                    if (!privateDnsActive(primary)) {
                        LinkedHashSet<String> v4Servers = new LinkedHashSet<>();
                        LinkedHashSet<String> v6Servers = new LinkedHashSet<>();
                        // Use the leading (VPN or primary) network's resolvers alone whenever it
                        // supplies any, falling back to the underlying network only for split VPNs
                        // that carry no DNS servers of their own.
                        for (LinkProperties lp : allProps) {
                            if (privateDnsActive(lp)) break;
                            for (InetAddress a : lp.getDnsServers()) {
                                if (a == null || a.isAnyLocalAddress() || a.isLoopbackAddress()) continue;
                                String host = a.getHostAddress();
                                if (host == null || host.isEmpty()) continue;
                                if (a instanceof Inet4Address) {
                                    if (v4Servers.size() < 4) v4Servers.add(host);
                                } else {
                                    if (v6Servers.size() < 4) v6Servers.add(host);
                                }
                            }
                            if (!v4Servers.isEmpty() || !v6Servers.isEmpty()) break;
                        }
                        LinkedHashSet<String> servers = new LinkedHashSet<>(v4Servers);
                        for (String v6 : v6Servers) {
                            if (servers.size() >= 8) break;
                            servers.add(v6);
                        }
                        for (String host : servers) {
                            out.write((host + "\n").getBytes(StandardCharsets.UTF_8));
                        }
                    }
                }
            }
            if (!tmp.renameTo(dns)) throw new IOException("Cannot publish DNS servers");
        } catch (IOException e) {
            tmp.delete();
            dns.delete();
            Log.w("iDroid", "Cannot update network-dns", e);
        }
    }

    static boolean privateDnsActive(LinkProperties properties) {
        return Build.VERSION.SDK_INT >= 28
                && (properties.getPrivateDnsServerName() != null || properties.isPrivateDnsActive());
    }
}
