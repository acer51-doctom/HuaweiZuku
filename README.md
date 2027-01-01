# Huzuku

A fork of [Shizuku](https://github.com/RikkaApps/Shizuku) for Huawei devices. Uninstall the official Shizuku app before installing Huzuku: both declare the same API permission, so Android does not allow them side by side.

This project is to write a fix for the following issue: adb gets reset after unplugging your device and Shizuku stops.

## How to make it work (Huawei/EMUI/HarmonyOS 2-4.3)
1. Plug your device in your computer. Make sure to have USB Debugging and ADB in Charge Only mode enabled.
2. Open Huzuku and tap **Enable recovery** on the Huawei card.
3. Start Huzuku over USB with the command Huzuku shows (`adb shell .../libshizuku.so`).
4. Optional: run `adb tcpip 5555` as a fallback for when you are away from your Wi-Fi (see the risks below).
5. Unplug. Huzuku may stop for a moment before picking up again and restarting.

After every reboot, repeat step 3 (and step 4 if you use it).

Please read below what it does to understand the risks and info! <br>
Huzuku still works like normal Shizuku on non EMUI or HarmonyOS devices.

## Automatic recovery on Huawei devices

On Huawei devices (EMUI and HarmonyOS before NEXT), the home screen shows a card that lets you turn on automatic recovery. While it is on, a foreground service watches the Huzuku server and, if it exits, reconnects to ADB on the device itself and starts it again. It tries two routes, in this order:

1. **Wireless debugging** (Android 11 and later), only on Wi-Fi networks you have approved. While it is on, the device listens on a TCP port on that Wi-Fi and advertises it over mDNS, like any device with wireless debugging on. Connections are TLS-encrypted and only paired keys are accepted, unlike port 5555.
2. **Port 5555** (`127.0.0.1:5555`), only if you opened it with `adb tcpip 5555`.

To stop it, use **Stop recovery** on the card or in the ongoing notification. This does not switch wireless debugging off; Huawei removed the switch for it, so use **Settings > Startup > Forget trusted Wi-Fi networks**, turn Wi-Fi off and on, or reboot. If you hid the card, turn on **Settings > Startup > Show Huawei recovery card** to bring it back.

### How wireless debugging is set up

Huawei removed the "Allow wireless debugging on this network?" dialog (so switching wireless debugging on snaps straight back off) and the pairing code screen, but kept the framework underneath. While the Huzuku server runs it has the shell's permissions, so Huzuku does what the missing screens did:

- if you have approved the Wi-Fi network you are on, it trusts it (`IAdbManager.allowWirelessDebugging`, the same as `adb shell service call adb 4 i32 1 s16 <BSSID>`) and switches wireless debugging on;
- if its key is not paired yet, it opens a pairing session with a code it chooses (`IAdbManager.enablePairingByQrCode`, `service call adb 9`) and pairs its own key.

This runs whenever the server starts and whenever you connect to a Wi-Fi network while it runs. Pairing happens once; paired keys survive reboots.

Huzuku never trusts a network on its own. The first time it sees a network, it asks in a **Trust this Wi-Fi?** notification and on the home screen card; only tapping **Trust** adds it (by BSSID) to Huzuku's approved list. Don't approve public or shared networks: anyone on them can see the wireless debugging port, even though they cannot connect without a paired key. **Settings > Startup > Forget trusted Wi-Fi networks** clears the list and switches wireless debugging off. Android itself keeps trusting a network until the next reboot, but Huzuku no longer uses it.

Only one pairing session is ever opened at a time. Opening a second one while the first is still waiting crashes `system_server` on Android 12 (a soft reboot), so attempts are serialised and spaced at least a minute apart.

### Why a reboot always needs USB

Android 12 forgets trusted Wi-Fi networks at boot. It is an AOSP bug in `AdbDebuggingManager`'s key store loader (AOSP bug 236299256), fixed in Android 13 but not backported by Huawei, and it cannot be worked around without root. Until the network is trusted again, wireless debugging cannot be switched on, so after every reboot Huzuku has to be started over USB once. From then on it recovers by itself until the next reboot. Huzuku still tries once Wi-Fi is connected after a reboot, so if a Huawei update fixes this, it will work without USB.

### Things to know

- Wireless debugging recovery only works on a Wi-Fi network that was trusted during the current boot. Connecting to a network you have approved while Huzuku runs trusts it again; a new network waits until you tap **Trust**.
- A mesh network has a different BSSID per access point, and a router has one for each band (2.4 GHz and 5 GHz), so you may be asked once per access point. Android switches wireless debugging off when you move between them; Huzuku notices and sets it up again.
- If Android refuses to switch wireless debugging on (as it does after a reboot), Huzuku tries less and less often, up to every 10 minutes, to save battery. Connecting to Wi-Fi or starting the server makes it try again at once.
- `adb tcpip 5555` exposes ADB to every network the device joins, unencrypted. Strangers still need an authorized key, but anyone on the same network can make an "Allow USB debugging?" prompt appear, and tapping Allow by mistake gives them full ADB access. Use it only if you need recovery away from Wi-Fi, and keep ADB authorization enabled. The app never opens the port itself. It closes again at reboot.
- Some builds never see their own wireless debugging port over mDNS, so Huzuku also remembers the last working port and scans local ports. It only talks to ports that use TLS, so another app listening there cannot misuse its ADB key.
- EMUI may still stop the foreground service. Allow the app to run in the background in the system settings (Settings > Battery > App launch: manage manually, all switches on).

## Names that still say "Shizuku"

The app is called Huzuku, but some hooks and internal names keep the old Shizuku name. These are things that cannot be changed without breaking compatibility:

- The API permission `moe.shizuku.manager.permission.API_V23`, the `moe.shizuku.privileged.api.intent.extra.BINDER` key, the `moe.shizuku.client.*` metadata and the `.shizuku` provider suffix. Apps that support Shizuku have these built in and could not connect if they were renamed.
- The `rikka.shizuku.*` and `moe.shizuku.*` code packages and classes. They are shared with the Shizuku API library or follow the original source code, so that upstream fixes can still be merged.
- Internal process, file and intent names such as `shizuku_server`, `libshizuku.so`, `rish_shizuku.dex` and `rikka.shizuku.intent.action.REQUEST_BINDER`. The server, starter and `rish` use them to find each other.

Messages about "legacy Shizuku", links to the Shizuku documentation, and the original README and license below also keep the name, because they refer to the original project.

Here is the original README.md:


# Shizuku

## Background

When developing apps that requires root, the most common method is to run some commands in the su shell. For example, there is an app that uses the `pm enable/disable` command to enable/disable components.

This method has very big disadvantages:

1. **Extremely slow** (Multiple process creation)
2. Needs to process texts (**Super unreliable**)
3. The possibility is limited to available commands
4. Even if ADB has sufficient permissions, the app requires root privileges to run

Shizuku uses a completely different way. See detailed description below.

## User guide & Download

<https://shizuku.rikka.app/>

## How does Shizuku work?

First, we need to talk about how app use system APIs. For example, if the app wants to get installed apps, we all know we should use `PackageManager#getInstalledPackages()`. This is actually an interprocess communication (IPC) process of the app process and system server process, just the Android framework did the inner works for us.

Android uses `binder` to do this type of IPC. `Binder` allows the server-side to learn the uid and pid of the client-side, so that the system server can check if the app has the permission to do the operation.

Usually, if there is a "manager" (e.g., `PackageManager`) for apps to use, there should be a "service" (e.g., `PackageManagerService`) in the system server process. We can simply think if the app holds the `binder` of the "service", it can communicate with the "service". The app process will receive binders of system services on start.

Shizuku guides users to run a process, Shizuku server, with root or ADB first. When the app starts, the `binder` to Shizuku server will also be sent to the app.

The most important feature Shizuku provides is something like be a middle man to receive requests from the app, sent them to the system server, and send back the results. You can see the `transactRemote` method in `rikka.shizuku.server.ShizukuService` class, and `moe.shizuku.api.ShizukuBinderWrapper` class for the detail.

So, we reached our goal, to use system APIs with higher permission. And to the app, it is almost identical to the use of system APIs directly.

## Developer guide

### API & sample

https://github.com/RikkaApps/Shizuku-API

### Migrating from pre-v11

> Existing applications still works, of course.

https://github.com/RikkaApps/Shizuku-API#migration-guide-for-existing-applications-use-shizuku-pre-v11

### Attention

1. ADB permissions are limited

   ADB has limited permissions and different on various system versions. You can see permissions granted to ADB [here](https://github.com/aosp-mirror/platform_frameworks_base/blob/master/packages/Shell/AndroidManifest.xml).

   Before calling the API, you can use `ShizukuService#getUid` to check if Shizuku is running user ADB, or use `ShizukuService#checkPermission` to check if the server has sufficient permissions.

2. Hidden API limitation from Android 9

   As of Android 9, the usage of the hidden APIs is limited for normal apps. Please use other methods (such as <https://github.com/LSPosed/AndroidHiddenApiBypass>).

3. Android 8.0 & ADB

   At present, the way Shizuku service gets the app process is to combine `IActivityManager#registerProcessObserver` and `IActivityManager#registerUidObserver` (26+) to ensure that the app process will be sent when the app starts. However, on API 26, ADB lacks permissions to use `registerUidObserver`, so if you need to use Shizuku in a process that might not be started by an Activity, it is recommended to trigger the send binder by starting a transparent activity.

4. Direct use of `transactRemote` requires attention

   * The API may be different under different Android versions, please be sure to check it carefully. Also, the `android.app.IActivityManager` has the aidl form in API 26 and later, and `android.app.IActivityManager$Stub` exists only on API 26.

   * `SystemServiceHelper.getTransactionCode` may not get the correct transaction code, such as `android.content.pm.IPackageManager$Stub.TRANSACTION_getInstalledPackages` does not exist on API 25 and there is `android.content.pm.IPackageManager$Stub.TRANSACTION_getInstalledPackages_47` (this situation has been dealt with, but it is not excluded that there may be other circumstances). This problem is not encountered with the `ShizukuBinderWrapper` method.

## Developing Shizuku itself

### Build

- Clone with `git clone --recurse-submodules`
- Run gradle task `:manager:assembleDebug` or `:manager:assembleRelease`

The `:manager:assembleDebug` task generates a debuggable server. You can attach a debugger to `shizuku_server` to debug the server. Be aware that, in Android Studio, "Run/Debug configurations" - "Always install with package manager" should be checked, so that the server will use the latest code.

## License

All code files in this project are licensed under Apache 2.0

Under Apache 2.0 section 6, specifically:

* You are **FORBIDDEN** to use `manager/src/main/res/mipmap*/ic_launcher*.png` image files, unless for displaying Shizuku itself.

* You are **FORBIDDEN** to use `Shizuku` as app name or use `moe.shizuku.privileged.api` as application id or declare `moe.shizuku.manager.permission.*` permission.
