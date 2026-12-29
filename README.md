# Lost & Phoned

Turn an old Android phone into a vehicle tracker. One app, two jobs:

- **Tracker**: the old phone that stays in the vehicle.
- **Viewer**: your own phone, with a live map, trips, zones and alerts.

Works on Android 5 and later. Data goes to a Firebase project that you own.

## What it does

- Live position, speed and battery level
- Trip history on a map, by day
- Zones, with alerts when the vehicle leaves or arrives
- Movement guard, switched on by hand or automatically every night
- Alerts for speed, low battery, lost power, and a tracker that has gone quiet
- Saves readings while there's no signal and sends them later

## Set up

### 1. Firebase (once)

1. At <https://console.firebase.google.com>, create a project. Analytics isn't needed.
2. **Authentication > Sign-in method**: turn on **Email/Password**.
3. **Authentication > Users > Add user**: make one account for yourself, with a strong password. Both phones use it.
4. **Authentication > Settings > User actions**: untick **Enable create (sign-up)**, so nobody else can make an account.
5. **Realtime Database > Create database**: pick a location near you and start in **locked mode**.
6. On the database's **Rules** tab, paste in [`firebase/database.rules.json`](firebase/database.rules.json) and publish.
   Each account can then only see its own data.
7. Note two values:
   - the **database address** at the top of the Data tab (`https://...`)
   - the **Web API key** in Project settings. If it isn't shown, add a Web app to the project and copy `apiKey` from its settings.

These two values only say which project to talk to. They end up inside every copy of the app, so they aren't what protects your data: the password, the rules and step 4 do that.

### 2. GitHub secrets (once)

In the repo, open **Settings > Secrets and variables > Actions** and add:

| Secret | Value |
| --- | --- |
| `LP_KEYSTORE_B64` | Signing key, base64 encoded |
| `LP_KEYSTORE_PASSWORD` | Its password |
| `FIREBASE_API_KEY` | Web API key |
| `FIREBASE_DATABASE_URL` | Database address |

Builds are only published once the signing key is set. Without the Firebase values, the app asks for them when you first sign in. That also lets anyone use their own project: tap **Change Firebase project** on the sign-in screen.

### 3. Install

After adding the secrets, run **Actions > Build APK > Run workflow**. Every push to `main` also builds an APK and attaches it to a new entry under **Releases**. Install the same APK on both phones.

1. **Your phone**: sign in with your email and password, then choose **It's my own phone**. Allow notifications, and in Settings tap **Let alerts arrive in the background**.
2. **Old phone**: sign in with the same account, choose **It stays in the vehicle**, then **Start tracking**. Clear any orange **Fix** buttons.

## Signing

Android only installs an update if it's signed with the same key as the installed app. Keep a backup of the key: if you lose it, you'll have to uninstall the app from both phones before installing a new build. Never commit it.

To make your own key:

```sh
keytool -genkeypair -keystore lp.keystore -alias lostandphoned -keyalg RSA -keysize 3072 -validity 20000 -dname "CN=Lost and Phoned"
base64 -w0 lp.keystore
```

## How it works

| File | Job |
| --- | --- |
| `Engine.kt` | Decides parked or moving, and when to alert. No Android code, fully unit tested. |
| `TrackerService.kt` | Reads GPS and battery, queues readings, uploads them, fetches settings |
| `AlertService.kt` | Listens for alerts on your phone, and notices if the tracker goes quiet |
| `Cloud.kt` | Firebase sign-in and database over HTTPS. The Firebase SDK is not used because it needs Android 7 or later. |
| `assets/viewer/` | The map, trips, zones, alerts and settings screens |

Nothing alerts on a single GPS reading, because one bad position is common. Expect a movement alert within about a minute of the vehicle setting off.

Data lives under `users/<account id>/` as `live`, `points/<UTC day>/<time>`, `alerts` and `config`. The tracker deletes old trips and alerts itself.

## Good to know

- **Heat**: a dashboard in summer can kill a phone battery. Keep the phone out of direct sun and use a good charger.
- **Vehicle battery**: always-on power draws a little all the time. Use a hardwire kit with a low-voltage cut-off if the vehicle stands for long periods.
- **Old phone**: use a screen lock, and don't leave your main Google account on it. Whoever takes the vehicle may find it.
- **Other drivers**: tell anyone who uses the vehicle that it's tracked.
- **Maps** come from OpenStreetMap's public servers, which are fine for personal use but not for a widely shared app. Switch to a paid or self-hosted map source before publishing.

## Licence

[MIT](LICENSE).

[Leaflet](https://leafletjs.com) 1.9.4 is bundled (BSD 2-Clause, see `assets/viewer/leaflet-LICENSE.txt`). Map data © OpenStreetMap contributors.
