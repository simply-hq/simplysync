# SimplySync has moved

The project now lives at [simplysync/simplysync](https://github.com/simplysync/simplysync).

Find the latest source and releases, open issues, and submit pull requests there.
Read the [developer docs](https://simplysync.org/docs).

## Quickstart: a source-owned React Native app

<!-- quickstart:react-native:start -->
SimplySync is clone-only: the app owns the exact source it ships. This path
needs Git, Bun, and either Xcode or Android Studio.

```sh
# Clone only Expo/React Native and its source dependencies.
curl -fsSL https://raw.githubusercontent.com/simplysync/simplysync/main/clone-simplysync.sh |
  sh -s -- react-native simplysync-mobile
cd simplysync-mobile

# Derive your app from the checked-in TodoList client.
sh scaffold-simplysync.sh react-native my-notes
bun install --no-save
bun run build

# iOS Simulator
bun run --cwd apps/my-notes ios

# Android Emulator (use this instead of the iOS command)
bun run --cwd apps/my-notes android
```

If Expo reports that Metro port 8081 is already in use, rerun the same platform
command with `--port 8082`.

The app now writes to its local SQLite database and keeps working offline. Save
the recovery key and choose **I saved this key**.

If you only want the canonical React Native example, skip the scaffold command
and use `apps/todolist/expo` in the launch command.

For sync across real devices, [use SimplySync Cloud](https://cloud.simplysync.org/)
or [host your own relay](https://simplysync.org/self-hosting). The engine is
MIT-licensed. Cloud is a recurring personal relay subscription. Each subscriber
puts their own private relay URL into the app’s **Relay URL** setting on both
devices. Restore the same app recovery phrase on device two and add a todo on
device one. The receipt license key recovers the Cloud relay page. Only the
app recovery phrase can recover the encrypted rows.
<!-- quickstart:react-native:end -->
