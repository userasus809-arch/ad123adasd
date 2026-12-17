// SPDX-License-Identifier: GPL-3.0-or-later

package android.net.wifi;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

/**
 * Compile-only AOSP / Mainline Wifi APEX stub (API 29..37).
 */
public interface INetworkRequestUserSelectionCallback extends IInterface {
    String DESCRIPTOR = "android.net.wifi.INetworkRequestUserSelectionCallback";

    void select(WifiConfiguration wifiConfig) throws RemoteException;

    void reject() throws RemoteException;

    abstract class Stub extends Binder implements INetworkRequestUserSelectionCallback {
        public Stub() {
            attachInterface(this, DESCRIPTOR);
        }

        public static INetworkRequestUserSelectionCallback asInterface(IBinder obj) {
            if (obj == null) return null;
            IInterface iin = obj.queryLocalInterface(DESCRIPTOR);
            if (iin instanceof INetworkRequestUserSelectionCallback) {
                return (INetworkRequestUserSelectionCallback) iin;
            }
            throw new RuntimeException("Stub!");
        }

        @Override
        public IBinder asBinder() {
            return this;
        }
    }
}
