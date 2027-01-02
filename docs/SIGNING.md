# Signing a release

Do this once. **Keep the key and password safe and backed up.** Without them you cannot update the app for people who installed it.

From the `android` folder:

```bash
keytool -genkeypair -v -keystore esa-release.jks -alias esa -keyalg RSA -keysize 4096 -validity 10000
cat > keystore.properties <<'EOF'
storeFile=esa-release.jks
storePassword=YOUR_PASSWORD
keyAlias=esa
keyPassword=YOUR_PASSWORD
EOF
```

Edit `keystore.properties` with your real password. Both files are ignored by git. Never commit them.

Build and check:

```bash
./gradlew assembleRelease
$ANDROID_HOME/build-tools/*/apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk
```

## Publish on GitHub

1. Add the secrets (repo **Settings → Secrets and variables → Actions**): `KEYSTORE_BASE64` (output of `base64 -w0 esa-release.jks`) and `KEY_PASSWORD`.
2. Push a tag: `git tag v1.0 && git push origin v1.0`.

The **Release** workflow builds the signed APK and attaches it to a new release.

For Google Play you would also need an app bundle (`bundleRelease`) and a newer target SDK.
