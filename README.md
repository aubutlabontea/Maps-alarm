# ProxiWake

Application Android de réveil par proximité d'une destination.

## Première version

- Choix d'une destination en touchant la carte OpenStreetMap ou par recherche d'adresse.
- Rayon d'alerte configurable : 500 m, 1 km, 2 km, 5 km ou 10 km.
- Suivi GPS en service de premier plan avec notification persistante.
- Notification sonore et vibration à l'entrée dans le rayon sélectionné.

## Compilation

Ouvrir ce dossier dans Android Studio, laisser Gradle synchroniser le projet, puis lancer la configuration `app` sur un appareil ou un émulateur Android (API 26 minimum). La compilation requiert JDK 17 et le SDK Android 35. En ligne de commande, lancer `./gradlew assembleDebug` ; l'APK sera généré dans `app/build/outputs/apk/debug/`.

La localisation et les notifications doivent être autorisées. Pour un suivi fiable, laisser le service actif et désactiver l'optimisation de batterie de l'appareil pour ProxiWake. Le géocodage dépend du service fourni par l'appareil et peut ne pas être disponible hors ligne.

Les cartes utilisent les tuiles OpenStreetMap ; leur attribution est affichée dans l'application.
