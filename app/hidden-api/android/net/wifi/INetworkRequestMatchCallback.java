// SPDX-License-Identifier: GPL-3.0-or-later

package android.net.wifi;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;

import java.util.List;

/**
 * Compile-only AOSP / Mainline Wifi APEX stub (API 29..37).
 */
public interface INetworkRequestMatchCallback extends IInterface {
    String DESCRIPTOR = "android.net.wifi.INetworkRequestMatchCallback";

    void onUserSelectionCallbackRegistration(
            INetworkRequestUserSelectionCallback userSelectionCallback
    ) throws RemoteException;

    void onAbort() throws RemoteException;

    void onMatch(List<ScanResult> scanResults) throws RemoteException;

    void onUserSelectionConnectSuccess(WifiConfiguration wifiConfig) throws RemoteException;

    void onUserSelectionConnectFailure(WifiConfiguration wifiConfig) throws RemoteException;

    abstract class Stub extends Binder implements INetworkRequestMatchCallback {
        public static final int TRANSACTION_onUserSelectionCallbackRegistration = IBinder.FIRST_CALL_TRANSACTION;
        public static final int TRANSACTION_onAbort = IBinder.FIRST_CALL_TRANSACTION + 1;
        public static final int TRANSACTION_onMatch = IBinder.FIRST_CALL_TRANSACTION + 2;
        public static final int TRANSACTION_onUserSelectionConnectSuccess = IBinder.FIRST_CALL_TRANSACTION + 3;
        public static final int TRANSACTION_onUserSelectionConnectFailure = IBinder.FIRST_CALL_TRANSACTION + 4;

        public Stub() {
            attachInterface(this, DESCRIPTOR);
        }

        public static INetworkRequestMatchCallback asInterface(IBinder obj) {
            if (obj == null) return null;
            IInterface iin = obj.queryLocalInterface(DESCRIPTOR);
            if (iin instanceof INetworkRequestMatchCallback) {
                return (INetworkRequestMatchCallback) iin;
            }
            throw new RuntimeException("Stub!");
        }

        @Override
        public IBinder asBinder() {
            return this;
        }

        @Override
        @SuppressWarnings("deprecation")
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == TRANSACTION_onUserSelectionCallbackRegistration) {
                INetworkRequestUserSelectionCallback cb =
                        data != null ? INetworkRequestUserSelectionCallback.Stub.asInterface(data.readStrongBinder()) : null;
                onUserSelectionCallbackRegistration(cb);
                return true;
            } else if (code == TRANSACTION_onAbort) {
                onAbort();
                return true;
            } else if (code == TRANSACTION_onMatch) {
                List<ScanResult> list = data != null ? data.createTypedArrayList(ScanResult.CREATOR) : null;
                onMatch(list);
                return true;
            } else if (code == TRANSACTION_onUserSelectionConnectSuccess) {
                WifiConfiguration cfg =
                        data != null ? data.readParcelable(WifiConfiguration.class.getClassLoader()) : null;
                onUserSelectionConnectSuccess(cfg);
                return true;
            } else if (code == TRANSACTION_onUserSelectionConnectFailure) {
                WifiConfiguration cfg =
                        data != null ? data.readParcelable(WifiConfiguration.class.getClassLoader()) : null;
                onUserSelectionConnectFailure(cfg);
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    }
}
