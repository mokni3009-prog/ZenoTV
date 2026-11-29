# Zeno TV

Lecteur vidéo Android natif (Kotlin) — ExoPlayer + VLC. Base du projet
(structure + repo + CI + signature) ; les interfaces, les moteurs et la
base de données sont construits par les autres équipes sur cette base.

- **Package :** `com.zenotv.app`
- **Version :** 1.0.0 (versionCode 1)
- **minSdk :** 23 (Android 6.0) — **targetSdk / compileSdk :** 36
- **Langue de l'interface :** français (par défaut)
- **Moteurs :** ExoPlayer (par défaut) + libVLC (secours)
- **APK :** universel (arm64-v8a + armeabi-v7a)
- **Sources :** lien m3u / lien m3u8 / fichier m3u local — sans Xtream,
  sans Stalker, sans EPG.

## Versions (stables, vérifiées 2026-11-29)

| Composant | Version |
|---|---|
| Kotlin | 2.4.21 |
| Android Gradle Plugin | 9.5.1 (Gradle 9.6.0, JDK 17) |
| KSP | 2.3.12 |
| Media3 (ExoPlayer) | 1.11.1 |
| Room | 2.8.5 |
| OkHttp | 5.4.0 |
| libVLC | 3.7.8 |
| Material | 1.13.0 |
| core-ktx / appcompat / activity-ktx / lifecycle | 1.18.0 / 1.8.0 / 1.13.0 / 2.11.1 |

Note : core-ktx 1.19.1 et OkHttp 5.5.x sont les dernières stables, mais
leurs AAR exigent compileSdk 37+ — incompatibles avec le compileSdk 36
imposé (§33). 1.18.0 et 5.4.0 sont les dernières stables compatibles
avec compileSdk 36 (vérifié dans `aar-metadata.properties` de chaque AAR).

Les dépendances non vérifiées à une version stable plus récente
(constraintlayout, recyclerview, fragment-ktx, guava, cast-framework,
jcifs-ng, androidx.media) gardent les versions de Zeno Player.

## Build

Le build se fait sur GitHub Actions (`.github/workflows/build-apk.yml`) :
chaque push sur `main` construit l'APK release signé et publie une
release GitHub avec l'APK universel.

Le keystore de signature n'est **jamais** commité : il est fourni par
le secret GitHub `RELEASE_KEYSTORE_BASE64` (avec
`RELEASE_KEYSTORE_PASSWORD`, `RELEASE_KEY_ALIAS`,
`RELEASE_KEY_PASSWORD`).

## Signature

- Keystore dédié Zeno TV (PKCS12, RSA 2048, alias `zeno-tv`,
  CN=Zeno TV, valable 2026-2056) — c'est la clé permanente de toutes
  les versions de Zeno TV, elle ne change jamais.
- Empreinte SHA-256 du certificat :
  `9C:4E:0E:4C:D9:C3:F0:9F:1A:31:81:21:72:D2:EC:33:14:14:47:E3:F9:43:D1:F3:2E:BB:56:0D:76:76:B5:95`

## Fonctionnalités (base reprise de Zeno Player)

- Double moteur ExoPlayer + VLC, un seul actif à la fois, bascule automatique
- Stabilité du direct : reconnexion silencieuse, récupération en 3 couches, watchdog, profils de buffer par réseau
- Sources : vidéos de l'appareil, m3u (URL / fichier local), m3u8 (HLS) — contenu séparé en Chaînes / Films / Séries
- Sous-titres SRT/ASS/VTT, chapitres, vitesse 0,25–4×, égaliseur 10 bandes, volume jusqu'à 200 %
- Gestes, Chromecast, LAN (SMB/FTP/WebDAV/UPnP), bibliothèque avec affiches
- Reprise, favoris, historique, saut auto intro/générique, épisode suivant auto
- PiP + lecture en arrière-plan, minuteur d'arrêt, verrouillage enfant
- Rapports d'erreurs + autotest, mise à jour dans l'application
- Écran de démarrage (1,5 s) : logo, nom, trois promesses
