// SPDX-License-Identifier: GPL-3.0-or-later

package android.net.wifi;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

public interface IWifiManager extends IInterface {
    boolean startScan(String packageName, String featureId) throws RemoteException;
    boolean startScan(String packageName) throws RemoteException;
    WifiInfo getConnectionInfo(String callingPackage, String callingFeatureId) throws RemoteException;
    WifiInfo getConnectionInfo(String callingPackage) throws RemoteException;
    void allowAutojoin(int netId, boolean enableAutojoin) throws RemoteException;
    void registerNetworkRequestMatchCallback(INetworkRequestMatchCallback callback) throws RemoteException;
    void unregisterNetworkRequestMatchCallback(INetworkRequestMatchCallback callback) throws RemoteException;
    void registerNetworkRequestMatchCallback(
            IBinder binder, INetworkRequestMatchCallback callback, int callbackIdentifier) throws RemoteException;
    void unregisterNetworkRequestMatchCallback(int callbackIdentifier) throws RemoteException;

    abstract class Stub extends Binder implements IWifiManager {
        public static IWifiManager asInterface(IBinder obj) {
            throw new RuntimeException("Stub!");
        }
    }
}
