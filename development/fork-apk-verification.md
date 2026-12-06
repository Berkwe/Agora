# Fork APK Verification

The feature branch runs the existing Build APK test gate on GitHub Actions. The build job derives
both F-Droid APKs from the same commit and uploads them independently, with `SHA256SUMS`. It builds
Sherpa and PRoot using the same source-build steps as upstream and checks the PRoot libraries in
the arm64 release APK. The runner tests the ZIP, verifies the signing certificate with
`apksigner`, and checks the application ID and ABI of both APKs. Downloaded artifacts can be
rechecked against `SHA256SUMS` without building the app.

- **agora-fdroid-debug** uses upstream's debug settings (`com.newoether.agora.screenshots`,
  `x86_64` and debug signing). It is not a native APK for an arm64 phone.
- **agora-fdroid-release** uses upstream's optimized release settings (`com.newoether.agora`,
  `arm64-v8a`). In a fork with no signing secrets it uses upstream's debug-key fallback. It can
  be installed on a compatible device as a new install, but cannot update an official release
  signed by a different key. CI-generated debug keys may also differ between runners. This fork's
  package and APK are not official or endorsed. Do not uninstall an existing app without a backup
  if its data matters.

Unit tests and signature verification do not establish device notification behavior, Android
permission prompts, UI appearance or a live Proton connection. Those checks are separate from
artifact generation. Upstream review can be split into protocol/notifications, permission policy
and UI, and subagent thinking. The fork-specific Actions trigger and dual artifact checks need not
be part of an upstream proposal.
