// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.RouteInfo;
import android.os.Build;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Publishes active IPv4 prefixes, next-hop gateways, and DNS servers for ikernel's dual-NIC
 * routing (en0 = Wi-Fi / CarPlay LAN, en1 = non-Wi-Fi WAN), and provides an SCM_RIGHTS
 * socket-binding server (<home>/net-bind.sock) so en1 traffic binds to a validated VPN
 * (not riding on unvalidated CarPlay Wi-Fi) or a validated non-Wi-Fi network (cellular,
 * Ethernet, etc.) via Network.bindSocket(). en1 is never bound to TRANSPORT_WIFI.
 */
final class NetworkLink extends ConnectivityManager.NetworkCallback {
    private static NetworkLink current;
    private final ConnectivityManager cm;
    private final File home;
    private final File file;
    private final File lockFile;
    private RandomAccessFile lockRaf;
    private FileLock publisherLock;

    private Network defaultNetwork;
    private Network wifiNetwork;
    private boolean wifiValidated;
    private Network cellularNetwork;
    private boolean cellularRequested;
    private final LinkedHashSet<Network> nonWifiNetworks = new LinkedHashSet<>();
    private final LinkedHashSet<Network> validatedNonWifiNetworks = new LinkedHashSet<>();
    private final LinkedHashSet<Network> vpnNetworks = new LinkedHashSet<>();
    private final LinkedHashSet<Network> validatedVpnNetworks = new LinkedHashSet<>();
    private final LinkedHashSet<Network> vpnOnUnvalidatedWifi = new LinkedHashSet<>();

    private LocalSocket bindListeningSocket;
    private LocalServerSocket bindServer;
    private Thread bindThread;

    private final ConnectivityManager.NetworkCallback wifiCallback = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) {
            synchronized (NetworkLink.class) {
                if (current != NetworkLink.this) return;
                wifiNetwork = network;
                NetworkCapabilities caps = null;
                try { caps = cm.getNetworkCapabilities(network); } catch (RuntimeException ignored) { }
                wifiValidated = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                reevaluateVpnUnderlaysLocked();
                syncCellularRequest();
                refreshAll();
            }
        }

        @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
            synchronized (NetworkLink.class) {
                if (current != NetworkLink.this) return;
                wifiNetwork = network;
                boolean validated = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                if (validated == wifiValidated) return;
                wifiValidated = validated;
                reevaluateVpnUnderlaysLocked();
                syncCellularRequest();
                refreshAll();
            }
        }

        @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
            synchronized (NetworkLink.class) {
                if (current != NetworkLink.this) return;
                wifiNetwork = network;
                refreshAll();
            }
        }

        @Override public void onLost(Network network) {
            synchronized (NetworkLink.class) {
                if (current != NetworkLink.this) return;
                if (network.equals(wifiNetwork)) {
                    wifiNetwork = null;
                    wifiValidated = false;
                    reevaluateVpnUnderlaysLocked();
                    syncCellularRequest();
                    refreshAll();
                }
            }
        }
    };

    private final ConnectivityManager.NetworkCallback validatedCallback = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) {
            synchronized (NetworkLink.class) {
                if (current != NetworkLink.this) return;
                updateValidatedNetworkLocked(network, null);
                refreshAll();
            }
        }

        @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
            synchronized (NetworkLink.class) {
                if (current != NetworkLink.this) return;
                updateValidatedNetworkLocked(network, caps);
                refreshAll();
            }
        }

        @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
            synchronized (NetworkLink.class) {
                if (current != NetworkLink.this) return;
                updateValidatedNetworkLocked(network, null);
                refreshAll();
            }
        }

        @Override public void onLost(Network network) {
            synchronized (NetworkLink.class) {
                if (current != NetworkLink.this) return;
                boolean changed = nonWifiNetworks.remove(network);
                changed |= validatedNonWifiNetworks.remove(network);
                changed |= validatedVpnNetworks.remove(network);
                changed |= vpnOnUnvalidatedWifi.remove(network);
                if (changed) refreshAll();
            }
        }
    };

    private final ConnectivityManager.NetworkCallback cellularCallback = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) {
            synchronized (NetworkLink.class) {
                if (current != NetworkLink.this) return;
                cellularNetwork = network;
                updateValidatedNetworkLocked(network, null);
                refreshAll();
            }
        }

        @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
            synchronized (NetworkLink.class) {
                if (current != NetworkLink.this) return;
                cellularNetwork = network;
                updateValidatedNetworkLocked(network, caps);
                refreshAll();
            }
        }

        @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
            synchronized (NetworkLink.class) {
                if (current != NetworkLink.this) return;
                cellularNetwork = network;
                refreshAll();
            }
        }

        @Override public void onLost(Network network) {
            synchronized (NetworkLink.class) {
                if (current != NetworkLink.this) return;
                if (network.equals(cellularNetwork)) cellularNetwork = null;
                validatedNonWifiNetworks.remove(network);
                nonWifiNetworks.remove(network);
                refreshAll();
            }
        }
    };

    private final ConnectivityManager.NetworkCallback vpnCallback = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) {
            synchronized (NetworkLink.class) {
                if (current != NetworkLink.this) return;
                vpnNetworks.add(network);
                updateVpnStatusLocked(network, null);
                refreshAll();
            }
        }

        @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
            synchronized (NetworkLink.class) {
                if (current != NetworkLink.this) return;
                vpnNetworks.add(network);
                updateVpnStatusLocked(network, caps);
                refreshAll();
            }
        }

        @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
            synchronized (NetworkLink.class) {
                if (current != NetworkLink.this) return;
                vpnNetworks.add(network);
                updateVpnStatusLocked(network, null);
                refreshAll();
            }
        }

        @Override public void onLost(Network network) {
            synchronized (NetworkLink.class) {
                if (current != NetworkLink.this) return;
                vpnNetworks.remove(network);
                validatedVpnNetworks.remove(network);
                vpnOnUnvalidatedWifi.remove(network);
                refreshAll();
            }
        }
    };

    private NetworkLink(ConnectivityManager cm, File home) {
        this.cm = cm;
        this.home = home;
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
        if (cm == null || (current != null && current.home.equals(home))) return;
        try {
            if (current != null) current.stop();
            current = new NetworkLink(cm, home);
            current.defaultNetwork = cm.getActiveNetwork();
            current.startBindServer();
            cm.registerDefaultNetworkCallback(current);
            NetworkRequest wifiReq = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build();
            cm.registerNetworkCallback(wifiReq, current.wifiCallback);
            NetworkRequest validatedReq = new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build();
            cm.registerNetworkCallback(validatedReq, current.validatedCallback);
            NetworkRequest vpnReq = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build();
            cm.registerNetworkCallback(vpnReq, current.vpnCallback);
            current.refreshAll();
            current.acquireLock();
        } catch (RuntimeException e) {
            if (current != null) {
                current.stop();
                current = null;
            }
            Log.w("iDroid", "Default network unavailable", e);
        }
    }

    private void stop() {
        try { cm.unregisterNetworkCallback(this); } catch (RuntimeException ignored) { }
        try { cm.unregisterNetworkCallback(wifiCallback); } catch (RuntimeException ignored) { }
        try { cm.unregisterNetworkCallback(validatedCallback); } catch (RuntimeException ignored) { }
        try { cm.unregisterNetworkCallback(vpnCallback); } catch (RuntimeException ignored) { }
        if (cellularRequested) {
            try { cm.unregisterNetworkCallback(cellularCallback); } catch (RuntimeException ignored) { }
            cellularRequested = false;
        }
        cellularNetwork = null;
        if (bindServer != null) {
            try { bindServer.close(); } catch (IOException ignored) { }
            bindServer = null;
        }
        if (bindListeningSocket != null) {
            try { bindListeningSocket.close(); } catch (IOException ignored) { }
            bindListeningSocket = null;
        }
        if (bindThread != null) {
            bindThread.interrupt();
            bindThread = null;
        }
        releaseLock();
    }

    private boolean isVpnUnderlyingUnvalidatedWifiLocked(NetworkCapabilities caps) {
        if (wifiNetwork == null || wifiValidated) return false;
        if (Build.VERSION.SDK_INT >= 33 && caps != null) {
            @SuppressWarnings("unchecked")
            List<Network> underlying = null;
            try {
                java.lang.reflect.Method m = caps.getClass().getMethod("getUnderlyingNetworks");
                Object res = m.invoke(caps);
                if (res instanceof List) underlying = (List<Network>) res;
            } catch (Throwable ignored) {
            }
            if (underlying != null && !underlying.isEmpty()) {
                boolean hasNonWifi = false;
                boolean hasWifi = false;
                for (Network u : underlying) {
                    if (u == null) continue;
                    if (u.equals(wifiNetwork)) {
                        hasWifi = true;
                        continue;
                    }
                    try {
                        NetworkCapabilities uc = cm.getNetworkCapabilities(u);
                        if (uc != null && !uc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                                && !uc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                                && uc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                            hasNonWifi = true;
                        }
                    } catch (RuntimeException ignored) {
                    }
                }
                return hasWifi && !hasNonWifi;
            }
        }
        // Fallback when underlying networks are unavailable: if Android's active default
        // is unvalidated Wi-Fi and no validated non-Wi-Fi network exists, treat the VPN
        // as riding on the unvalidated Wi-Fi.
        return validatedNonWifiNetworks.isEmpty() && wifiNetwork.equals(defaultNetwork);
    }

    private void updateVpnStatusLocked(Network network, NetworkCapabilities caps) {
        NetworkCapabilities nc = caps;
        if (nc == null) {
            try { nc = cm.getNetworkCapabilities(network); } catch (RuntimeException ignored) { }
        }
        if (nc == null || !nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return;
        boolean validated = nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        if (validated) {
            validatedVpnNetworks.add(network);
        } else {
            validatedVpnNetworks.remove(network);
        }
        if (isVpnUnderlyingUnvalidatedWifiLocked(nc)) {
            vpnOnUnvalidatedWifi.add(network);
        } else {
            vpnOnUnvalidatedWifi.remove(network);
        }
    }

    private void reevaluateVpnUnderlaysLocked() {
        for (Network vpn : vpnNetworks) {
            updateVpnStatusLocked(vpn, null);
        }
    }

    private void updateValidatedNetworkLocked(Network network, NetworkCapabilities caps) {
        NetworkCapabilities nc = caps;
        if (nc == null) {
            try { nc = cm.getNetworkCapabilities(network); } catch (RuntimeException ignored) { }
        }
        if (nc == null) return;
        if (nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            vpnNetworks.add(network);
            updateVpnStatusLocked(network, nc);
            return;
        }
        if (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            // Never place Wi-Fi into en1's non-Wi-Fi candidate sets.
            nonWifiNetworks.remove(network);
            validatedNonWifiNetworks.remove(network);
            return;
        }
        if (nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            nonWifiNetworks.add(network);
            if (nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                validatedNonWifiNetworks.add(network);
            } else {
                validatedNonWifiNetworks.remove(network);
            }
            reevaluateVpnUnderlaysLocked();
        }
    }

    private void syncCellularRequest() {
        boolean wantCellular = wifiNetwork != null && !wifiValidated;
        if (wantCellular && !cellularRequested) {
            try {
                NetworkRequest req = new NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build();
                cm.requestNetwork(req, cellularCallback);
                cellularRequested = true;
            } catch (RuntimeException e) {
                Log.w("iDroid", "Cannot request cellular WAN", e);
            }
        } else if (!wantCellular && cellularRequested) {
            try { cm.unregisterNetworkCallback(cellularCallback); } catch (RuntimeException ignored) { }
            cellularRequested = false;
            cellularNetwork = null;
        }
    }

    private void startBindServer() {
        File sockFile = new File(home, "net-bind.sock");
        sockFile.delete();
        try {
            LocalSocket local = new LocalSocket(LocalSocket.SOCKET_STREAM);
            local.bind(new LocalSocketAddress(sockFile.getAbsolutePath(),
                    LocalSocketAddress.Namespace.FILESYSTEM));
            bindListeningSocket = local;
            bindServer = new LocalServerSocket(local.getFileDescriptor());
            bindThread = new Thread(() -> runBindServer(bindServer), "iDroid-NetBind");
            bindThread.setDaemon(true);
            bindThread.start();
        } catch (IOException e) {
            if (bindListeningSocket != null) {
                try { bindListeningSocket.close(); } catch (IOException ignored) { }
                bindListeningSocket = null;
            }
            bindServer = null;
            Log.w("iDroid", "Cannot start net-bind server", e);
        }
    }

    private void runBindServer(LocalServerSocket server) {
        while (!Thread.currentThread().isInterrupted()) {
            try (LocalSocket client = server.accept()) {
                int sel = client.getInputStream().read();
                if (sel == 2) {
                    // Resolve IPv4 on the selected en1 Network via Network.getAllByName()
                    // so Android Private DNS / DoT / VPN DNS policies are preserved.
                    java.io.InputStream in = client.getInputStream();
                    int hi = in.read();
                    int lo = in.read();
                    int len = (hi >= 0 && lo >= 0) ? ((hi << 8) | lo) : -1;
                    ByteArrayOutputStream resp = new ByteArrayOutputStream(18);
                    if (len > 0 && len <= 255) {
                        byte[] hostBytes = new byte[len];
                        int got = 0;
                        while (got < len) {
                            int r = in.read(hostBytes, got, len - got);
                            if (r <= 0) break;
                            got += r;
                        }
                        if (got == len) {
                            String host = new String(hostBytes, StandardCharsets.UTF_8);
                            Network target = selectBindNetwork(1);
                            if (target != null) {
                                try {
                                    InetAddress[] addrs = target.getAllByName(host);
                                    ByteArrayOutputStream v4 = new ByteArrayOutputStream(16);
                                    int count = 0;
                                    for (InetAddress a : addrs) {
                                        if (a instanceof Inet4Address && count < 4) {
                                            v4.write(a.getAddress());
                                            count++;
                                        }
                                    }
                                    resp.write(0);
                                    resp.write(count);
                                    resp.write(v4.toByteArray());
                                } catch (IOException | RuntimeException e) {
                                    resp.write(0);
                                    resp.write(0);
                                }
                            } else {
                                resp.write(1);
                                resp.write(0);
                            }
                        } else {
                            resp.write(1);
                            resp.write(0);
                        }
                    } else {
                        resp.write(1);
                        resp.write(0);
                    }
                    client.getOutputStream().write(resp.toByteArray());
                    continue;
                }
                FileDescriptor[] fds = client.getAncillaryFileDescriptors();
                int ack = 1;
                if (fds != null && fds.length > 0 && fds[0] != null) {
                    try {
                        Network target = selectBindNetwork(sel);
                        if (target != null) {
                            target.bindSocket(fds[0]);
                            ack = 0;
                        }
                    } catch (IOException | RuntimeException ignored) {
                    } finally {
                        for (FileDescriptor fd : fds) {
                            if (fd != null) {
                                try { Os.close(fd); } catch (ErrnoException ignored) { }
                            }
                        }
                    }
                }
                client.getOutputStream().write(ack);
            } catch (IOException e) {
                if (bindServer != server) break;
            }
        }
    }

    static <T> T selectEn1Target(
            Collection<T> validatedVpns,
            Set<T> vpnsOnUnvalidatedWifi,
            Collection<T> validatedNonWifi,
            T cellularNet,
            Collection<T> nonWifiNets,
            T wifiNet) {
        if (validatedVpns != null) {
            for (T vpn : validatedVpns) {
                if (vpn == null) continue;
                if (wifiNet != null && vpn.equals(wifiNet)) continue;
                if (vpnsOnUnvalidatedWifi != null && vpnsOnUnvalidatedWifi.contains(vpn)) continue;
                return vpn;
            }
        }
        if (validatedNonWifi != null) {
            for (T n : validatedNonWifi) {
                if (n != null && (wifiNet == null || !n.equals(wifiNet))) return n;
            }
        }
        return null;
    }

    private Network selectBindNetwork(int selector) {
        synchronized (NetworkLink.class) {
            if (selector == 0) return wifiNetwork;
            return selectEn1Target(
                    validatedVpnNetworks,
                    vpnOnUnvalidatedWifi,
                    validatedNonWifiNetworks,
                    cellularNetwork,
                    nonWifiNetworks,
                    wifiNetwork);
        }
    }

    @Override public void onAvailable(Network network) {
        synchronized (NetworkLink.class) {
            if (current != this) return;
            defaultNetwork = network;
            reevaluateVpnUnderlaysLocked();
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
            reevaluateVpnUnderlaysLocked();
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

    static <T> List<T> orderNetworksForWan(
            T defaultNet,
            T wifiNet,
            boolean wifiValidated,
            T cellularNet,
            Collection<T> nonWifiNets,
            Collection<T> vpnNets) {
        return orderNetworksForWan(
                defaultNet,
                wifiNet,
                wifiValidated,
                cellularNet,
                nonWifiNets,
                vpnNets,
                Collections.emptySet(),
                Collections.emptySet());
    }

    static <T> List<T> orderNetworksForWan(
            T defaultNet,
            T wifiNet,
            boolean wifiValidated,
            T cellularNet,
            Collection<T> nonWifiNets,
            Collection<T> vpnNets,
            Collection<T> validatedVpns,
            Set<T> vpnsOnUnvalidatedWifi) {
        LinkedHashSet<T> ordered = new LinkedHashSet<>();
        boolean preferNonWifi = wifiNet != null && !wifiValidated;
        if (preferNonWifi) {
            // Keep route/DNS publication strictly aligned with selectEn1Target(): only validated
            // VPNs (not riding unvalidated Wi-Fi) and validated non-Wi-Fi networks qualify for en1.
            T primary = selectEn1Target(
                    validatedVpns,
                    vpnsOnUnvalidatedWifi,
                    nonWifiNets,
                    cellularNet,
                    nonWifiNets,
                    wifiNet);
            if (primary != null) ordered.add(primary);
            if (validatedVpns != null) {
                for (T vpn : validatedVpns) {
                    if (vpn == null || vpn.equals(wifiNet)) continue;
                    if (vpnsOnUnvalidatedWifi != null && vpnsOnUnvalidatedWifi.contains(vpn)) continue;
                    ordered.add(vpn);
                }
            }
            if (nonWifiNets != null) {
                for (T n : nonWifiNets) {
                    if (n != null && !n.equals(wifiNet)) ordered.add(n);
                }
            }
            return new ArrayList<>(ordered);
        }
        if (validatedVpns != null) ordered.addAll(validatedVpns);
        if (vpnNets != null) ordered.addAll(vpnNets);
        if (defaultNet != null) ordered.add(defaultNet);
        if (wifiNet != null) {
            ordered.add(wifiNet);
            // When Wi-Fi is validated, prefer en0 and avoid exposing standby non-Wi-Fi networks on en1.
            if (wifiValidated) return new ArrayList<>(ordered);
        }
        if (cellularNet != null) ordered.add(cellularNet);
        if (nonWifiNets != null) ordered.addAll(nonWifiNets);
        return new ArrayList<>(ordered);
    }

    private List<LinkProperties> collectOrderedLinkProperties() {
        Network activeDefault = defaultNetwork;
        try {
            Network active = cm.getActiveNetwork();
            if (active != null) activeDefault = active;
        } catch (RuntimeException ignored) {
        }
        List<Network> nets = orderNetworksForWan(
                activeDefault,
                wifiNetwork,
                wifiValidated,
                cellularNetwork,
                validatedNonWifiNetworks,
                vpnNetworks,
                validatedVpnNetworks,
                vpnOnUnvalidatedWifi);
        List<LinkProperties> out = new ArrayList<>(nets.size());
        for (Network n : nets) {
            try {
                LinkProperties lp = cm.getLinkProperties(n);
                if (lp != null) out.add(lp);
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
        File tmp = new File(home, "network-v4.tmp");
        try {
            LinkedHashSet<Integer> writtenAddrs = new LinkedHashSet<>();
            try (DataOutputStream out = new DataOutputStream(new FileOutputStream(tmp))) {
                for (LinkProperties properties : allProps) {
                    boolean hasDefault = hasFullV4Default(properties);
                    byte[] gateway = hasDefault ? selectDefaultGateway(properties.getRoutes()) : new byte[4];
                    boolean hasGateway = (gateway[0] | gateway[1] | gateway[2] | gateway[3]) != 0;
                    for (LinkAddress a : properties.getLinkAddresses()) {
                        if (!(a.getAddress() instanceof Inet4Address)) continue;
                        byte[] addrBytes = a.getAddress().getAddress();
                        int ipInt = ((addrBytes[0] & 0xff) << 24) | ((addrBytes[1] & 0xff) << 16)
                                | ((addrBytes[2] & 0xff) << 8) | (addrBytes[3] & 0xff);
                        if (ipInt == 0 || !writtenAddrs.add(ipInt)) continue;
                        int prefix = a.getPrefixLength();
                        if (hasDefault && !hasGateway && prefix > 30) {
                            // 464XLAT CLAT (192.0.0.4/32) and /32 WireGuard TUN interfaces need a /30
                            // subnet so configd IPMonitor sees an on-subnet Ethernet router != addr.
                            prefix = 30;
                        }
                        int mask = prefix <= 0 ? 0 : -1 << (32 - prefix);
                        byte[] entryGw = gateway;
                        if (hasDefault && !hasGateway && prefix > 0 && prefix <= 30) {
                            int hostPart = ipInt & ~mask;
                            int peerInt = (ipInt & mask) | (hostPart == 1 ? 2 : 1);
                            entryGw = new byte[]{
                                    (byte) (peerInt >>> 24),
                                    (byte) (peerInt >>> 16),
                                    (byte) (peerInt >>> 8),
                                    (byte) peerInt
                            };
                        }
                        out.write(addrBytes);
                        out.writeInt(mask);
                        out.write(entryGw);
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
            writeDns(null);
            Log.w("iDroid", "Cannot update network-v4", e);
        }
    }

    // Active DNS servers, one per line (IPv4 servers first so carrier IPv6 resolvers do not
    // crowd them out), for the kernel's UDP resolver fallback and idroid-dns's ServerAddresses.
    // Publishes an empty list when strict or active opportunistic Private DNS is enabled.
    private void writeDns(List<LinkProperties> allProps) {
        File dns = new File(home, "network-dns");
        File tmp = new File(home, "network-dns.tmp");
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(bytes)) {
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
            byte[] next = bytes.toByteArray();
            // A duplicate callback must not lose a valid publication to a failed
            // staging write. Compare the file itself: absence is not an empty policy.
            try {
                if (Files.isRegularFile(dns.toPath(), LinkOption.NOFOLLOW_LINKS) && dns.length() == next.length
                        && Arrays.equals(next, Files.readAllBytes(dns.toPath()))) return;
            } catch (IOException ignored) {
                // An unreadable publication still needs replacing.
            }
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(next);
            }
            if (!tmp.renameTo(dns)) throw new IOException("Cannot publish DNS servers");
        } catch (IOException e) {
            tmp.delete();
            dns.delete();
        }
    }

    static boolean privateDnsActive(LinkProperties lp) {
        if (lp == null || Build.VERSION.SDK_INT < 28) return false;
        String server = lp.getPrivateDnsServerName();
        return (server != null && !server.isEmpty()) || lp.isPrivateDnsActive();
    }
}
