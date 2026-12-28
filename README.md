# WiFi Drop

Recevez sur une tablette Android les fichiers envoyés depuis l'iPhone, en Wi-Fi local, sans câble ni compte.

- **L'APK** (`app/`) démarre un petit serveur web sur la tablette et affiche son adresse + un QR code.
- **La page web** (`app/src/main/assets/index.html`) est envoyée par la tablette elle-même : on l'ouvre sur l'iPhone (Safari ou le navigateur de FreeMilk) à l'adresse affichée, on choisit ses fichiers, ils arrivent sur la tablette.
- Sur la tablette, un fichier `.apk` reçu s'installe d'une touche ; les autres fichiers s'ouvrent ou se partagent.
- Les fichiers reçus arrivent dans **Téléchargements/WiFi Drop**, donc visibles dans « Mes fichiers » ; une case dans l'app permet de revenir au dossier privé de l'application.

## Installer

1. Ouvrir la page **Releases** du dépôt et télécharger `WiFiDrop.apk` (la dernière version).
2. Sur la tablette, ouvrir le fichier téléchargé et autoriser l'installation depuis cette source.
3. Ouvrir **WiFi Drop**, laisser la tablette et l'iPhone sur le même Wi-Fi.
4. Sur l'iPhone, ouvrir l'adresse affichée (ou scanner le QR code), choisir ses fichiers, c'est envoyé.

L'application fonctionne à partir d'Android 4.1 (Jelly Bean) et l'APK est signé en v1 (JAR) pour être accepté par les anciens Android.

## Développement

Le dépôt se compile tout seul sur GitHub Actions (`.github/workflows/build-apk.yml`) : chaque envoi sur `main` produit l'APK et une release.

- `app/src/main/java/com/freemilk/wifidrop/WebServer.java` : serveur HTTP (page web, envoi `PUT /api/upload`, liste, téléchargement, suppression).
- `app/src/main/java/com/freemilk/wifidrop/MainActivity.java` : interface de la tablette, QR code, installation des APK.
- `app/src/main/assets/index.html` : la page web utilisée sur l'iPhone.
- Port du serveur : 8080 par défaut (8081, 8082… si occupé).
