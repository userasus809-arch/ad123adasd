// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

public final class NetworkLinkTest {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) {
        // Validated VPN not on unvalidated Wi-Fi takes priority for en1.
        check("vpn-cell".equals(NetworkLink.selectEn1Target(
                Collections.singletonList("vpn-cell"),
                Collections.emptySet(),
                Collections.singletonList("cell"),
                "cell",
                Collections.singletonList("cell"),
                "wifi")), "validated VPN preferred");

        // VPN whose underlying network is unvalidated CarPlay Wi-Fi is skipped in favor of cellular.
        check("cell".equals(NetworkLink.selectEn1Target(
                Arrays.asList("vpn-carplay", "vpn-other"),
                new HashSet<>(Arrays.asList("vpn-carplay", "vpn-other")),
                Collections.singletonList("cell"),
                "cell",
                Collections.singletonList("cell"),
                "wifi")), "skip VPN over unvalidated Wi-Fi");

        // Ethernet / validated non-Wi-Fi fallback when no VPN exists.
        check("eth".equals(NetworkLink.selectEn1Target(
                Collections.emptyList(),
                Collections.emptySet(),
                Collections.singletonList("eth"),
                null,
                Collections.singletonList("eth"),
                "wifi")), "validated non-Wi-Fi fallback");

        // en1 must NEVER bind to Wi-Fi even if wifiNet is the only network passed.
        check(NetworkLink.selectEn1Target(
                Collections.singletonList("wifi"),
                Collections.emptySet(),
                Collections.singletonList("wifi"),
                "wifi",
                Collections.singletonList("wifi"),
                "wifi") == null, "en1 never binds to Wi-Fi");

        // en1 must NEVER fall back to unvalidated cellular or non-Wi-Fi networks.
        check(NetworkLink.selectEn1Target(
                Collections.emptyList(),
                Collections.emptySet(),
                Collections.emptyList(),
                "cell-unvalidated",
                Collections.singletonList("cell-unvalidated"),
                "wifi") == null, "en1 requires validated WAN");

        // orderNetworksForWan puts validated non-Wi-Fi VPN first when Wi-Fi is unvalidated,
        // matching selectEn1Target() even if an unvalidated VPN exists.
        List<String> order = NetworkLink.orderNetworksForWan(
                "wifi", "wifi", false, "cell",
                Collections.singletonList("cell"),
                Arrays.asList("vpn-unvalidated", "vpn-carplay", "vpn-cell"),
                Arrays.asList("vpn-carplay", "vpn-cell"),
                Collections.singleton("vpn-carplay"));
        check(!order.isEmpty() && "vpn-cell".equals(order.get(0)),
                "orderNetworksForWan prefers validated VPN not on unvalidated Wi-Fi");
        check(!order.contains("vpn-unvalidated"),
                "orderNetworksForWan skips unvalidated VPN when Wi-Fi is unvalidated");
        check(!order.contains("wifi"),
                "orderNetworksForWan excludes unvalidated Wi-Fi from WAN");

        // When only unvalidated cellular exists while Wi-Fi is unvalidated, publication and
        // socket binding both return empty/null consistently.
        List<String> unvalidatedOnly = NetworkLink.orderNetworksForWan(
                "wifi", "wifi", false, "cell-unvalidated",
                Collections.emptyList(),
                Collections.singletonList("vpn-unvalidated"),
                Collections.emptyList(),
                Collections.emptySet());
        check(unvalidatedOnly.isEmpty(),
                "orderNetworksForWan returns empty when no validated WAN exists");
    }
}
