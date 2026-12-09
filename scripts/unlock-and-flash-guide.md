# Unlocking & Flashing Minimal Android on Rabbit R1 (Official Path)

This guide uses Rabbit's **official Developer Mode & Bootloader Unlock** (RabbitOS 3+) so no firmware exploits or hardware hacks are needed.

> **Heads-up:** Unlocking the bootloader voids the Rabbit hardware warranty and erases user data on the device.

## Step 1 — Enable Official Developer Mode & Unlock Bootloader (Web Portal)
Developer Mode is configured in the **Rabbit Hole web portal** (not inside the physical R1's on-screen settings menu):

1. Ensure your Rabbit R1 is powered on, connected to Wi-Fi, and linked to your Rabbit account.
2. On the physical R1, open **Settings → About** to note your device's **IMEI**.
3. On your Mac/computer browser, log into **[https://hole.rabbit.tech](https://hole.rabbit.tech)** and go to **Settings → r1**.
4. Open **Enable Developer Mode**, type the required warranty-void acknowledgement phrase, enter your **IMEI**, and click **Void warranty and enable developer mode**.
5. Back in **Settings → r1** on `hole.rabbit.tech`, find **Device Modification** and select **Unlock** (allow bootloader unlock).
6. Connect your R1 via USB-C to your computer and let R1 Pilot / Fastboot finalize the unlock.

## Step 2 — Flash a Minimal ARM64 AOSP / LineageOS GSI (No GMS)
For **all-day battery life** on the 1,000 mAh battery, use a **vanilla (no-GApps / no-GMS)** ARM64 A/B VNDKLite GSI (for example, Andy Yan's vanilla LineageOS 20/21 ARM64 `bvN` GSI or clean AOSP ARM64 GSI).

1. Reboot into bootloader/fastboot:
   ```bash
   adb reboot bootloader
   fastboot devices
   ```
2. If not already unlocked in fastboot:
   ```bash
   fastboot flashing unlock
   ```
3. Wipe data and flash the minimal vanilla GSI into `fastbootd`:
   ```bash
   fastboot -w
   fastboot reboot fastboot
   fastboot flash system path/to/lineage-vanilla-arm64-bvN.img
   fastboot reboot
   ```
4. Once Android boots, enable **USB Debugging** in Settings → Developer Options.

## Step 3 — Provision R1 Pilot & Apply Extreme Battery Profile
Run the single-command provisioning script from this repo:
```bash
./scripts/setup-r1.sh
```
This automatically:
- Tunes display density (`wm density 180`) for crisp rendering on the 2.88" 480×640 TFT panel
- Installs the native `R1 Pilot` APK and grants mic & camera permissions
- Sets `R1 Pilot` as the default Home Launcher
- Enables writable permissions on `/sys/devices/platform/step_motor_ms35774/orientation` (if rooted) for the rotating camera eye
- Applies `./scripts/optimize-battery.sh` for 24h+ standby on 4G LTE SIM

## Step 4 — Verify Hardware Inputs (Optional)
If your chosen GSI maps the side PTT button or scroll wheel to a different keycode:
1. Run `./scripts/detect-inputs.sh` over USB while turning the wheel and pressing the side button.
2. Or simply tap **CFG → BIND PTT KEY** right inside the R1 Pilot app and press the side button once.
