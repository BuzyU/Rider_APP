> **ARCHIVED — Historical copywriting specification.** Superseded by live localized string resources (`mobile-app/app/src/main/res/values*/strings.xml`) and automated copy enforcement in `CopySlopGuardTest.kt`.

# RiderVoice UX Copy & Terminology Dictionary

This document serves as the single source of truth for all user-facing copy, terminology, strings, notifications, emails, and dialogs across RiderVoice (`mobile-app/` and `backend/`).

---

## 1. Core Principles

1. **Clear, Human, and Rider-Focused**: Riders use this app while gearing up or riding. Military, RF, and radio jargon (transceiver, frequency, dispatch, commission, operator, tune, transmit, manifest, dossier, firmware, telemetry) is strictly prohibited.
2. **Sentence Case**: Use standard sentence case ("Start a ride", "Invite friends", "Waiting for the host to start") instead of ALL-CAPS screaming.
3. **Action-Oriented Verbs**: Buttons should be direct and clear ("Create ride", "Start ride", "Send invite").
4. **Human Identity**: Riders are always identified by their chosen name/callsign (e.g. "Ravi", "Alex"), never by raw UID prefixes.
5. **No Mysterious Errors**: Every error maps to a contextual, helpful explanation with an actionable next step ("Try again", "Go home"). Never show raw server exceptions, HTTP status codes, or JSON blobs.

---

## 2. Complete Terminology Mapping

| Old Military / Radio Jargon | New Rider-Friendly Term | Context / Notes |
|---|---|---|
| TRANSCEIVER DASHBOARD / RIDERVOICE | Home | Main home screen |
| CHANNEL FREQUENCY MONITOR | Connection | Audio & server connection indicator |
| TACTICAL CHANNELS & CONTROLS | Quick actions | Home screen action buttons |
| HOST YOUR OWN CONVOY | Start a ride | Primary home action |
| JOIN CONVOY / TUNE INTO CONVOY | Join a ride | Secondary home action |
| CONVOY DISPATCH BENCH / NAME YOUR CONVOY | New ride | Create ride screen title |
| CONVOY CALLSIGN / NAME * | Ride name | Name of the group ride |
| CREATE CONVOY & INVITE SQUAD -> | Create ride | Primary action on setup screen |
| CONVOY MANIFEST | Ride lobby | Staging area before ride starts |
| SYNCHRONIZING MANIFEST... | Loading ride... | Lobby loading state |
| TUNED IN (n) | Joined (n) | Riders currently in the lobby/ride |
| STANDBY / PENDING (n) | Invited (n) | Riders invited but not yet accepted |
| DECLINED (n) | Declined (n) | Riders who declined the invite |
| TUNED IN . WAITING FOR HOST TO START RIDE | Waiting for the host to start | Rider status banner in lobby |
| FAILED TO START: <err> | (Contextual error messages) | Inline error handling |
| ADD CONVOY RIDERS / DISPATCH REINFORCEMENTS | Invite friends | Add riders to ride |
| COMMISSION SQUAD RIDER / ADD RIDER BY CALLSIGN | Add a friend | Friends list screen action |
| YOUR SQUAD / TRUSTED SQUAD | Friends | Friends tab & screens |
| COMMUNICATIONS DIRECTORY / DISPATCH INBOX | Friends / Invites | Navigation tabs |
| LEAVE CONVOY LOBBY? / LEAVE CONVOY VOICE? | Leave this ride? | Confirmation dialogs |
| REMOVE RIDER FROM CONVOY? | Remove <rider name>? | Host rider management |
| LEADER DEPARTURE | The host left | Notification when host leaves |
| DISENGAGE TRANSCEIVER? / SIGN OUT | Log out? | Profile / Settings sign out |
| REGISTER CALLSIGN / OPERATOR REGISTRATION | Create account | Account registration |
| COMMUNICATIONS CONSOLE LOGIN | Log in | Authentication screen |
| OPERATOR DOSSIER / CALIBRATE PROFILE | My profile / Edit profile | User profile |
| RIDER ACCOUNT / APP SETTINGS | Account / Settings | Settings navigation |
| STAY CONNECTED. RIDE UNITED. | Talk to your riding group, hands-free. | App tagline |
| VHF / CB VOICE NETWORK | (Removed) | Obsolete radio references |
| VOX / VOX ACTIVE / VOX Sensitivity | Hands-free talk / Hands-free is on / Hands-free sensitivity | Audio voice activation |
| PTT / Hardware PTT | Push to talk / Headset button | Push to talk mode / button |
| HUD / RIDE HUD / TACTICAL RADAR | Ride screen / Ride screen / Map | Live ride screen and map view |
| CHANNELS & FREQUENCY LOCK / RESET KEY | Ride code / New ride code | 8-character ride join code |
| EMERGENCY SOS TRANSMIT / DISTRESS ALERT | Emergency SOS / Send SOS now | Safety & distress features |
| INCOMING FREQUENCY DISPATCH / CONVOY INVITATION | Ride invite | Push & in-app ride invitation |
| TELEMETRY LOGBOOK / TRANSCEIVER FLIGHT LOG | My rides / Ride history | Past ride logs |
| TELEMETRY REPLAY / GPS REPLAY ACTIVE | Ride replay / Replaying ride | Route playback |
| CONVOY TELEMETRY & DIAGNOSTICS | Network test (beta) | Diagnostic metrics |
| TELEMETRY PRIVACY LEVEL / SQUAD VISIBLE | Who can see my ride / Friends only | Location privacy setting |
| HARDWARE TRANSCEIVER SETUP / HELMET AUDIO | Audio setup / Helmet audio | Audio device router settings |
| DEVICE HARDWARE HEALTH / INITIALIZING RF... | Phone check / Getting ready... | Diagnostic / startup check |
| FIRMWARE UPGRADE / OTA TRANSMISSION | App update / Check for updates | OTA app updater |
| WAYPOINT PLOTTER / ROUTING CHARACTERISTIC | Plan a route / Route type | Route planning preview |
| AUTOMATIC BROADCAST / CONNECTED ON SQUAD NET | Auto share / Connected | Status indicators |
| "Tactical Notes / Bio" | About me | User profile bio |


---

## 3. Offline Mesh Intercom Terminology & Copy

| Context / Element | User-Facing Copy | Description / Intent |
|---|---|---|
| Settings Toggle | Offline mesh intercom (beta) | Primary feature gate toggle in Settings |
| Settings Sub-toggle | Auto-switch when cellular drops | Enables automatic failover to local mesh |
| Mesh Lobby Title | Offline Group | Lobby screen title for offline pairing |
| Mesh Lobby Action | Create offline group | Initiates local Wi-Fi Hotspot mesh group |
| Mesh Lobby Join | Join offline group | Prompts for 6-digit group code to connect |
| Active HUD Header | Offline Mesh Intercom | Title on active HUD when running on mesh |
| Active HUD Signal | Nearby riders (n) | Number of active peer riders in mesh range |
| Hop Count Badge | Direct / (n) hops away | Multi-hop distance indicator |
| Status Pill: Online | LiveKit Online | Connected to central cellular WebRTC SFU |
| Status Pill: Offline | Offline Mesh | Connected via ad-hoc local Wi-Fi / UDP |
| Status Pill: Switching | Switching... | Debounced transition between transports |
| Error: No Network | Wi-Fi or Hotspot required | Instructs user to enable local Wi-Fi/Hotspot |
| Warning: Mic Collision | Mic in use by another app | Indicates Audio HAL hardware conflict |
| Settings Fallback (No Code) | Pair a backup code before the ride (HI: राइड से पहले बैकअप कोड पेयर करें, MR: राइडपूर्वी बेकअप कोड पेअर करा) | Prompts rider to configure pairing code before ride |
| Settings Fallback Action | Pair Backup Code (HI: बैकअप कोड पेयर करें, MR: बेकअप कोड पेअर करा) | Button navigating to offline mesh lobby |
| Room Screen Chip | Offline backup not ready (HI: ऑफलाइन बैकअप तैयार नहीं है, MR: ऑफलाइन बॅकअप तयार नाही) | Non-intrusive status chip during online ride |
| Banner Reason: No Code | Offline mesh unavailable: no backup code (HI: ऑफलाइन मेश अनुपलब्ध: बैकअप कोड नहीं है, MR: ऑफलाइन मेश अनुपलब्ध: बॅकअप कोड नाही) | Displayed on fallback unavailable banner |
| Diagnostics Buffer Drop | Dropped at Buffer (HI: बफ़र पर छोड़ा गया, MR: बफरवर सोडले) | Mesh diagnostics row counting frames dropped at incoming link buffer |
| Banner Reason: No Riders | Offline mesh unavailable: no nearby riders (HI: ऑफलाइन मेश अनुपलब्ध: कोई आस-पास राइडर नहीं, MR: ऑफलाइन मेश अनुपलब्ध: जवळ कोणीही रायडर नाही) | Displayed when total loss occurs with no mesh peers |
| Banner Reason: Handoff Failed | Offline mesh unavailable: handoff failed (HI: ऑफलाइन मेश अनुपलब्ध: हैंडऑफ विफल, MR: ऑफलाइन मेश अनुपलब्ध: हँडऑफ अयशस्वी) | Displayed when mesh transition execution fails |
| Overlay SOS Action | SOS (HI: SOS, MR: SOS) | Emergency SOS trigger on fallback overlay |
| Network Setup Title | Network Setup (HI: नेटवर्क सेटअप, MR: नेटवर्क सेटअप) | In-app numbered instruction card in offline lobby |
| Network Setup Step 1 | 1. One rider turns on their phone's Wi-Fi hotspot (HI: 1. एक राइडर अपने फ़ोन का वाई-फ़ाई हॉटस्पॉट चालू करे, MR: 1. एका रायडरने त्यांच्या फोनचा वाय-फाय हॉटस्पॉट सुरू करावा) | First step of network guide |
| Network Setup Step 2 | 2. Other riders connect to that Wi-Fi hotspot (HI: 2. अन्य राइडर्स उस वाई-फ़ाई हॉटस्पॉट से कनेक्ट करें, MR: 2. इतर रायडर्सनी त्या वाय-फाय हॉटस्पॉटशी कनेक्ट करावे) | Second step of network guide |
| Network Setup Step 3 | 3. All riders enter the same pairing code and tap Start (HI: 3. सभी राइडर्स समान पेयरिंग कोड दर्ज करें और स्टार्ट दबाएं, MR: 3. सर्व रायडर्सनी एकच पेअरिंग कोड टाकावा आणि स्टार्ट दाबावे) | Third step of network guide |
| Backup Setup Instructions | Before riding: One rider enables Wi-Fi hotspot, others connect to it, and all save the same pairing code. (HI: सवारी से पहले: एक राइडर वाई-फ़ाई हॉटस्पॉट चालू करे, अन्य उससे कनेक्ट करें, और सभी समान पेयरिंग कोड सहेजें।, MR: राईडपूर्वी: एका रायडरने वाय-फाय हॉटस्पॉट सुरू करावा, इतरांनी त्याला कनेक्ट करावे, आणि सर्वांनी एकच पेअरिंग कोड सेव्ह करावा.) | Confirmation banner instruction for offline backup |
| Self-Test Hint (>20s 0 peers) | No nearby riders on this network. Are you on the same hotspot/Wi-Fi? Some networks block device-to-device traffic. (HI: इस नेटवर्क पर कोई आस-पास का राइडर नहीं मिला। क्या आप एक ही हॉटस्पॉट/वाई-फ़ाई पर हैं? कुछ नेटवर्क डिवाइस-टू-डिवाइस ट्रैफ़िक को ब्लॉक करते हैं।, MR: या नेटवर्कवर जवळपास कोणतेही रायडर्स आढळले नाहीत. तुम्ही एकाच हॉटस्पॉट/वाय-फायवर आहात का? काही नेटवर्क डिव्हाइस-टू-डिव्हाइस ट्रॅफिक ब्लॉक करतात.) | Plain-language self-test diagnostic hint |
| Settings No Wi-Fi Hardware | Device lacks Wi-Fi hardware. Offline mesh fallback requires Wi-Fi. (HI: डिवाइस में वाई-फ़ाई हार्डवेयर नहीं है। ऑफ़लाइन मेश फ़ॉलबैक के लिए वाई-फ़ाई आवश्यक है।, MR: डिव्हाइसमध्ये वाय-फाय हार्डवेअर नाही. ऑफलाइन मेश फॉलबॅकसाठी वाय-फाय आवश्यक आहे।) | Explanation when Automatic fallback is disabled due to missing hardware |
| Status Notification Channel | Convoy Status Alerts (HI Draft: काफ़िला स्थिति अलर्ट, MR Draft: ताफा स्थिती सूचना) | Notification channel name; Hindi/Marathi drafts (Marathi uses `ताफा`) pending native review |
| Alert: Offline Active | Convoy switched to offline voice (HI Draft: काफ़िला ऑफ़लाइन वॉइस पर स्विच हो गया, MR Draft: ताफा ऑफलाइन व्हॉइसवर स्विच झाला) | Helmet `STREAM_VOICE_CALL` TTS/tone + 60ms haptic + notification |
| Alert: Starting Offline | Switching convoy to offline voice… (HI Draft: काफ़िले को ऑफ़लाइन वॉइस पर स्विच किया जा रहा है…, MR Draft: ताफा ऑफलाइन व्हॉइसवर स्विच होत आहे…) | Spoken/notification cue when switching offline |
| Alert: Starting Online | Reconnecting convoy to online voice… (HI Draft: काफ़िले को ऑनलाइन वॉइस से पुनः जोड़ा जा रहा है…, MR Draft: ताफा परत ऑनलाइन व्हॉइसशी जोडत आहे…) | Spoken/notification cue during recovery |
| Alert: Online Active | Convoy back on online voice (HI Draft: काफ़िला वापस ऑनलाइन वॉइस पर है, MR Draft: ताफा परत ऑनलाइन व्हॉइसवर आला) | Helmet `STREAM_VOICE_CALL` TTS/tone + 60ms haptic + notification |
| Alert: Unavailable | Offline voice unavailable (HI Draft: ऑफ़लाइन वॉइस उपलब्ध नहीं है, MR Draft: ऑफलाइन व्हॉइस अनुपलब्ध आहे) | Link/fallback unavailable label |
| Alert: Wi-Fi Off | Wi-Fi is off — offline voice stopped (HI Draft: Wi-Fi बंद है — ऑफ़लाइन वॉइस रुक गया, MR Draft: Wi-Fi बंद आहे — ऑफलाइन व्हॉइस थांबला) | Critical helmet `TONE_PROP_NACK`/TTS + 3×50ms haptic pulse + notification |
| Alert: P2P Unsupported | Automatic link needs Android %1$d+. Manual hotspot still available. (HI Draft: स्वचालित लिंक के लिए Android %1$d+ आवश्यक है। मैनुअल हॉटस्पॉट उपलब्ध है।, MR Draft: स्वयंचलित लिंकसाठी Android %1$d+ आवश्यक आहे. मॅन्युअल हॉटस्पॉट उपलब्ध आहे.) | Shown for API 26–28 Level 1 phones |
| Alert: Link Failed | Automatic link failed after %1$d attempts (HI Draft: %1$d प्रयासों के बाद स्वचालित लिंक विफल रहा, MR Draft: %1$d प्रयत्नांनंतर स्वयंचलित लिंक अयशस्वी झाली) | `TONE_PROP_NACK`/TTS + 2×60ms haptic + notification after 8 attempts |
| Badge: Level 0 | Auto P2P Link (HI Draft: ऑटो P2P लिंक, MR Draft: ऑटो P2P लिंक) | Per-rider link badge in Lobby |
| Badge: Level 1 | Manual Hotspot Only (HI Draft: केवल मैनुअल हॉटस्पॉट, MR Draft: फक्त मॅन्युअल हॉटस्पॉट) | Per-rider link badge in Lobby |
| Diagnostics: Link Level | Link Level (HI Draft: लिंक स्तर, MR Draft: लिंक पातळी) | Diagnostics row label |
| Diagnostics: P2P Status | P2P Status (HI Draft: P2P स्थिति, MR Draft: P2P स्थिती) | Diagnostics row label |
| Diagnostics: GO IP | P2P GO IP (HI Draft: P2P GO IP, MR Draft: P2P GO IP) | Diagnostics row label |
| Diagnostics: Selected Hub | Selected P2P Hub (HI Draft: चयनित P2P हब, MR Draft: निवडलेला P2P हब) | Diagnostics row label |
