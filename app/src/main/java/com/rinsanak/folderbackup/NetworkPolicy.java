package com.rinsanak.folderbackup;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import java.io.IOException;

final class NetworkPolicy {
    static final String MOBILE_DATA = "use_mobile_data";

    static boolean mobileAllowed(Context context) {
        return Telegram.preferences(context).getBoolean(MOBILE_DATA, false);
    }

    static String waitingMessage(Context context) {
        return mobileAllowed(context) ? "Waiting for an internet connection" : "Waiting for Wi-Fi";
    }

    static Network select(Context context) {
        var manager = context.getSystemService(ConnectivityManager.class);
        if (manager == null) return null;
        Network active = manager.getActiveNetwork();
        var capabilities = active == null ? null : manager.getNetworkCapabilities(active);
        if (capabilities != null && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            return allowed(capabilities, mobileAllowed(context)) ? active : null;
        }
        if (allowed(capabilities, false)) return active;
        for (Network network : manager.getAllNetworks()) {
            var candidate = manager.getNetworkCapabilities(network);
            if (allowed(candidate, false) && candidate.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                return network;
            }
        }
        return allowed(capabilities, mobileAllowed(context)) ? active : null;
    }

    private static boolean allowed(NetworkCapabilities capabilities, boolean mobile) {
        return capabilities != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            && (mobile || (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)));
    }

    static Network require(Context context) throws IOException {
        Network network = select(context);
        if (network == null) throw new IOException(waitingMessage(context));
        return network;
    }

    static void observe(Context context, Runnable changed) {
        var manager = context.getSystemService(ConnectivityManager.class);
        if (manager == null) return;
        var callback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) { changed.run(); }
            @Override public void onLost(Network network) { changed.run(); }
            @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities capabilities) { changed.run(); }
        };
        manager.registerDefaultNetworkCallback(callback);
        manager.registerNetworkCallback(new NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),
            new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) { changed.run(); }
                @Override public void onLost(Network network) { changed.run(); }
                @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities capabilities) { changed.run(); }
            });
    }
}
