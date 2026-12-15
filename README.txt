ThadiNaNaCam - drone phone camera streamer
==========================================
Build: push this folder to a GitHub repo -> Actions -> "Build ThadiNaNaCam APK" -> download artifact ThadiNaNaCam-apk.

Use:
 1. Install the APK on the DRONE phone, open it, press START STREAMING (allow camera + notifications).
 2. Stream address:  http://<phone-ip>:8080/        (viewer page)
                     http://<phone-ip>:8080/stream  (MJPEG, use in <img>)
                     http://<phone-ip>:8080/snapshot.jpg
 3. Over 4G: install Tailscale on both phones (same account), use the 100.x.x.x address.
 4. Phone settings: Battery -> ThadiNaNaCam -> Unrestricted.
