# Kinde Android SDK

The Kinde SDK for Android.

You can also use the Android starter kit [here](https://github.com/kinde-starter-kits/android-starter-kit).

[![PRs Welcome](https://img.shields.io/badge/PRs-welcome-brightgreen.svg?style=flat-square)](https://makeapullrequest.com) [![Kinde Docs](https://img.shields.io/badge/Kinde-Docs-eee?style=flat-square)](https://kinde.com/docs/developer-tools) [![Kinde Community](https://img.shields.io/badge/Kinde-Community-eee?style=flat-square)](https://thekindecommunity.slack.com)

## Documentation

For details on integrating this SDK into your project, head over to the [Kinde docs](https://kinde.com/docs/) and see the [Android SDK](https://kinde.com/docs/developer-tools/android-sdk/) doc 👍🏼.

## Configuring the redirect scheme

The SDK uses [AppAuth](https://github.com/openid/AppAuth-Android) to receive the
authentication redirect. You choose the redirect scheme for your app by defining
the `appAuthRedirectScheme` manifest placeholder. This must match the scheme of
the redirect URLs you register in Kinde and pass to `KindeSDK`.

> **Important:** This placeholder must be set in **your own app module's**
> `build.gradle` (e.g. `app/build.gradle`).

```groovy
// app/build.gradle
android {
    defaultConfig {
        manifestPlaceholders = [appAuthRedirectScheme: 'com.example.myapp']
    }
}
```

With the placeholder above, your redirect URLs would look like:

```kotlin
val kinde = KindeSDK(
    activity = this,
    loginRedirect = "com.example.myapp://callback",
    logoutRedirect = "com.example.myapp://logout",
    sdkListener = listener
)
```

> **Note:** From **v2.0.0**, defining `appAuthRedirectScheme` in your own app
> module's `build.gradle` is required. If the placeholder is missing, the
> manifest merge will fail at build time.
>
> **Upgrading from v1.6.0 or earlier:** those versions hardcoded the `kinde.sdk`
> scheme. To keep that exact behavior (keeping your redirect URLs or
> Kinde dashboard configuration as `kinde.sdk`), set `appAuthRedirectScheme: 'kinde.sdk'` in
> your app module's `build.gradle` e.g.

```groovy
// app/build.gradle 
android {
    defaultConfig {
        manifestPlaceholders = [appAuthRedirectScheme: 'kinde.sdk']
    }
}
```

## Accessing tokens without an Activity

Token state, refresh scheduling and API access live in an application-scoped
core, `KindeClient`, which is shared by every `KindeSDK` instance and survives
activity recreation. Wherever you need a token and don't have an activity — an
OkHttp interceptor, a background worker — use the core directly:

```kotlin
val client = KindeClient.getInstance(context)
val accessToken = client.getToken(TokenType.ACCESS_TOKEN)
```

Login, registration and logout open a browser tab, so they still require an
activity-bound `KindeSDK`, constructed in `onCreate` as shown above. Creating a
`KindeSDK` in every activity's `onCreate` (including after rotation) remains the
intended pattern — it is a thin facade, and all of them share the same
`KindeClient` state underneath.

## Token storage

The SDK keeps the session (access, ID and refresh tokens) and the signing keys in a
per-domain SharedPreferences file, encrypted with AES-256-GCM. The key is normally
generated in the Android Keystore and never leaves the device, so a copy of the file
can't be read elsewhere. If the Keystore can't be used, the SDK falls back to a random
software key stored in the `app_prefs_secure_key` SharedPreferences file. Sessions saved
by 2.2.0 and earlier are re-encrypted automatically on first read, so users stay signed
in across the upgrade.

Keystore keys are not included in backups, so a Keystore-encrypted session restored onto
another device can't be decrypted and reads as signed out. A session encrypted with the
software fallback key *can* be restored, together with its key, unless the app's backup
rules exclude both SharedPreferences files. Exclude shared preferences from backups:

```xml
<!-- AndroidManifest.xml -->
<application android:dataExtractionRules="@xml/data_extraction_rules" ...>

<!-- res/xml/data_extraction_rules.xml -->
<data-extraction-rules>
    <cloud-backup>
        <exclude domain="sharedpref" path="." />
    </cloud-backup>
    <device-transfer>
        <exclude domain="sharedpref" path="." />
    </device-transfer>
</data-extraction-rules>
```

## Management API

`getUsers()` and `createUser()` are deprecated and will be removed in the next major
version. They call Kinde's Management API, which only accepts machine-to-machine (M2M)
tokens: Kinde refuses them with a signed-in user's token, and an M2M client secret must
never be shipped in an app, where it can be extracted from the APK.

- For the signed-in user, use `getUserDetails()`, `getUser()` or `getUserProfileV2()`.
- For sign-up, use `register()`.
- For anything else the Management API does (listing or creating users, admin
  features), call your own backend, which checks the signed-in user's permissions and
  then calls the Management API with its M2M credentials.

## Publishing

The core team handles publishing.

## Contributing

Please refer to Kinde’s [contributing guidelines](https://github.com/kinde-oss/.github/blob/489e2ca9c3307c2b2e098a885e22f2239116394a/CONTRIBUTING.md).

## License

By contributing to Kinde, you agree that your contributions will be licensed under its MIT License.
