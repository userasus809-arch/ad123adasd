// SPDX-License-Identifier: GPL-3.0-or-later

package android.net.wifi;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

/**
 * Compile-only AOSP / Mainline Wifi APEX stub (API 29..37).
 */
public interface IActionListener extends IInterface {
    String DESCRIPTOR = "android.net.wifi.IActionListener";

    void onSuccess() throws RemoteException;

    void onFailure(int reason) throws RemoteException;

    abstract class Stub extends Binder implements IActionListener {
        public Stub() {
            attachInterface(this, DESCRIPTOR);
        }

        public static IActionListener asInterface(IBinder obj) {
            throw new RuntimeException("Stub!");
        }

        @Override
        public IBinder asBinder() {
            return this;
        }
    }
}
