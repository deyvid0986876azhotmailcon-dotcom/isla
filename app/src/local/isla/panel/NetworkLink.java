// SPDX-License-Identifier: GPL-3.0-or-later

package local.isla.panel;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.RouteInfo;
import android.os.Build;
import android.util.Log;

import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;

/** The default network's IPv4 prefixes and next hop, which an app cannot read from Linux's
 * routing tables. Keep one subscription across panel reconnections and activity recreation. */
final class NetworkLink extends ConnectivityManager.NetworkCallback {
    private static NetworkLink current;
    private final File file;
    private Network active;

    private NetworkLink(File home) {
        file = new File(home, "network-v4");
    }

    static synchronized void start(Context context, File home) {
        ConnectivityManager cm = context.getApplicationContext().getSystemService(ConnectivityManager.class);
        if (cm == null || (current != null && current.file.getParentFile().equals(home))) return;
        try {
            if (current != null) cm.unregisterNetworkCallback(current);
            current = new NetworkLink(home);
            current.active = cm.getActiveNetwork();
            current.write(current.active == null ? null : cm.getLinkProperties(current.active));
            cm.registerDefaultNetworkCallback(current);
        } catch (RuntimeException e) {
            current = null;
            Log.w("iDroid", "Default network unavailable", e);
        }
    }

    @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
        synchronized (NetworkLink.class) {
            if (current != this) return;
            active = network;
            write(properties);
        }
    }

    @Override public void onLost(Network network) {
        synchronized (NetworkLink.class) {
            if (current != this || !network.equals(active)) return;
            active = null;
            write(null);
        }
    }

    // One 16-byte record per IPv4 address. A direct default has no gateway.
    private void write(LinkProperties properties) {
        File tmp = new File(file.getParentFile(), "network-v4.tmp");
        try {
            try (DataOutputStream out = new DataOutputStream(new FileOutputStream(tmp))) {
                if (properties != null) {
                    byte[] gateway = new byte[4];
                    boolean hasDefault = false;
                    for (RouteInfo r : properties.getRoutes()) {
                        if (r.isDefaultRoute() && r.getDestination().getAddress() instanceof Inet4Address) {
                            hasDefault = true;
                            if (r.getGateway() instanceof Inet4Address) gateway = r.getGateway().getAddress();
                            break;
                        }
                    }
                    for (LinkAddress a : properties.getLinkAddresses()) {
                        if (!(a.getAddress() instanceof Inet4Address)) continue;
                        out.write(a.getAddress().getAddress());
                        int prefix = a.getPrefixLength();
                        out.writeInt(prefix == 0 ? 0 : -1 << (32 - prefix));
                        out.write(gateway);
                        out.writeInt(hasDefault ? 1 : 0);
                    }
                }
            }
            if (!tmp.renameTo(file)) throw new IOException("Cannot publish IPv4 routes");
            writeDns(properties);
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

    // The default network's DNS servers, one per line, for the kernel's UDP resolver
    // fallback on devices where Android's dnsproxyd socket is not connectable from an
    // app UID (and there is no /etc/resolv.conf to fall back on).
    //
    // Publish an empty list on a network with strict or active opportunistic
    // Private DNS so the guest cannot use a plaintext fallback there.
    private void writeDns(LinkProperties properties) {
        File dns = new File(file.getParentFile(), "network-dns");
        File tmp = new File(file.getParentFile(), "network-dns.tmp");
        try {
            try (DataOutputStream out = new DataOutputStream(new FileOutputStream(tmp))) {
                if (properties != null && !privateDnsActive(properties))
                    for (InetAddress a : properties.getDnsServers()) {
                        String host = a.getHostAddress();
                        if (host != null) out.write((host + "\n").getBytes(StandardCharsets.UTF_8));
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
