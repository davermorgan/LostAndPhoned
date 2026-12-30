# Lost & Phoned

Turn old Android phones into vehicle trackers. Everything lives in a **garage** that you run yourself:

- **Main phones** (yours, and anyone you invite) see a live map, trips, zones and alerts for every vehicle.
- **Spare phones** each stay in one vehicle and report on it. They can't see anything else.

Works for one person or several. Android 5 and later. The data stays in your own Cloudflare account.

## What it does

- Live position, speed and battery level for each vehicle
- Trip history on a map, by day
- Zones, with alerts when a vehicle leaves or arrives
- Movement guard, switched on by hand or automatically every night, showing who changed it
- Alerts for speed, low battery, lost power, and a tracker that has gone quiet
- Each person picks which alerts they get, per vehicle
- Trackers save readings while there's no signal and send them later

There are no accounts or passwords. A phone joins with a one-time code, and gets its own key that you can cancel from another phone.

## The one big rule

**Don't track people without their knowledge.** This is for your own vehicles, and everyone who drives one should know it's tracked. Secretly tracking someone can be a crime. It also makes you a creep, and you will burn in hell.

The app won't help you hide it: a phone that's tracking always shows a notification saying so.

## Set up

Do this once, on a computer.

### 1. Cloudflare

The free plan is enough.

1. In the [Cloudflare dashboard](https://dash.cloudflare.com), open **Workers & Pages** once. If it asks you to choose a `workers.dev` subdomain, do that.
2. Note your **Account ID**, shown on that page.
3. Go to **My Profile > API Tokens > Create Token**, use the **Edit Cloudflare Workers** template, limit it to your account, and copy the token.

### 2. GitHub

In the repo, open **Settings > Secrets and variables > Actions**. On the **Secrets** tab, add:

| Secret | Value |
| --- | --- |
| `CLOUDFLARE_API_TOKEN` | The token from step 1 |
| `CLOUDFLARE_ACCOUNT_ID` | Your account ID |
| `SETUP_CODE` | A long password that you make up. It starts garages, and recovers them if all else is lost. Save it in a password manager. |
| `LP_KEYSTORE_B64` | App signing key, base64 encoded |
| `LP_KEYSTORE_PASSWORD` | Its password |

Then run **Actions > Deploy server > Run workflow**. The end of its log shows the server's address, like `https://lostandphoned.<you>.workers.dev`. Opening it should say the server is running.

On the **Variables** tab, add `LP_SERVER_URL` with that address, so nobody has to type it into the app. Then run **Actions > Build APK**. The app appears under **Releases**.

To use your own domain instead, add a variable `LP_DOMAIN`, such as `garage.lostandphoned.app`, before deploying. The domain has to be on the same Cloudflare account, and the token needs access to it.

### 3. Phones

Install the same APK on every phone.

1. **Your phone**: tap **Start a new garage**. Save the recovery code it shows somewhere that isn't the phone. On the Garage page, tap **Let alerts arrive in the background**.
2. **Each vehicle**: on the Garage page, add the vehicle. Type the code it shows into the spare phone, then tap **Start tracking** there and clear any orange **Fix** buttons.
3. **Anyone else, or another phone of yours**: tap **Invite** on the Garage page and enter the code on their phone.

## If you lose a phone

| What happened | What to do |
| --- | --- |
| A spare phone, or the vehicle it's in | Leave it paired while it's still reporting. Afterwards, open the vehicle on the Garage page and unpair or replace it. Trips are kept. |
| Someone else's main phone | The owner removes it on the Garage page. |
| The owner's phone | On a new phone, tap **I have a recovery code**. The old phone is cut off. |
| The owner's phone and the recovery code | Tap **I've lost my recovery code**, then enter the garage's name and the setup code. |
| The setup code too | Set a new `SETUP_CODE` in the Cloudflare dashboard (the Worker's **Settings > Variables and Secrets**), then do the step above. Change the GitHub secret as well, or the next deploy puts the old one back. |

Your Cloudflare login is the final way back in, so make sure you can use it without your phone.

## Signing

Android only installs an update if it's signed with the same key as the installed app. Keep a backup of the key: if you lose it, you'll have to uninstall the app from both phones before installing a new build. Never commit it.

To make your own key:

```sh
keytool -genkeypair -keystore lp.keystore -alias lostandphoned -keyalg RSA -keysize 3072 -validity 20000 -dname "CN=Lost and Phoned"
base64 -w0 lp.keystore
```

## How it works

| Part | Job |
| --- | --- |
| `app/.../Engine.kt` | Decides parked or moving, and when to alert. No Android code, fully unit tested. |
| `app/.../TrackerService.kt` | On spare phones: reads GPS and battery, saves readings, reports to the server |
| `app/.../AlertService.kt` | On main phones: listens for alerts and shows them |
| `app/src/main/assets/viewer/` | The map, trips, zones, alerts and garage screens |
| `server/src/garage.ts` | One private store per garage: people, vehicles, trips, alerts, and who may do what |
| `server/src/codes.ts` | One-time codes, and limits on guessing them |

Alerts are worked out on the spare phone, so they're still recorded with the right time if it has no signal. Nothing alerts on a single GPS reading, because one bad position is common. Expect a movement alert within about a minute of the vehicle setting off.

Trackers check in every minute, and more often when moving. Main phones keep a line open to the server. If a mobile network silently drops it, the phone notices within about 10 minutes and catches up.

The server stores only hashes of phone keys and recovery codes, never the originals. Whoever holds the setup code, or runs the Cloudflare account, can get into any garage on that server.

To run the tests: `cd server && npm ci && npm test`, and `./gradlew testDebugUnitTest`.

## Good to know

- **Heat**: a dashboard in summer can kill a phone battery. Keep the phone out of direct sun and use a good charger.
- **Vehicle battery**: always-on power draws a little all the time. Use a hardwire kit with a low-voltage cut-off if the vehicle stands for long periods.
- **Spare phone**: use a screen lock, and don't leave your main Google account on it. Whoever takes the vehicle may find it.
- **Maps** come from OpenStreetMap's public servers, which are fine for personal use but not for a widely shared app. Switch to a paid or self-hosted map source before publishing.

## Licence

[MIT](LICENSE).

[Leaflet](https://leafletjs.com) 1.9.4 is bundled (BSD 2-Clause, see `assets/viewer/leaflet-LICENSE.txt`). Map data © OpenStreetMap contributors.
