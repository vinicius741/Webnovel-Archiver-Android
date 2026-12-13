# In-app updates

- The app only opens the release APK in the browser; Android's own installer does the update. An app that installed APKs itself (with `REQUEST_INSTALL_PACKAGES` and silent `PackageInstaller` updates) got the sideloaded release flagged as harmful by Play Protect. Do not bring a self-updater back.
- Play Protect decides on Google's servers. A fix can only be confirmed after a new release is installed and rescanned. If the warning stays, submit the release APK through Google's Play Protect appeal form.
- Installed apps read the hidden `<!-- app-update versionCode=N -->` marker in release notes to order releases; betas add `channel=beta`. Never remove the marker or change the stable form: apps already on phones parse it.
- Stable apps, including ones from before update channels existed, avoid betas only because GitHub never points *latest* at a prerelease. Never clear a beta's prerelease flag or mark a beta *latest*.
