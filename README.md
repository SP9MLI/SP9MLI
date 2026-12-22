# APRS HF Tracker — Android

Natywna aplikacja Android dla SP9MLI i radia FX-4CR.

## Stan
- [x] Szkielet projektu Kotlin
- [x] Natywne uprawnienia lokalizacyjne Android
- [x] Odczyt GPS przez Android LocationManager
- [ ] Port generatora AX.25 / AFSK 300 baud
- [ ] USB Audio IN/OUT
- [ ] USB Serial/CAT i PTT przez RTS
- [ ] Trwały zapis konfiguracji USB
- [ ] Obsługa reconnect

## Otwieranie
Otwórz katalog repozytorium w Android Studio jako projekt Gradle. Wymagany JDK 17 i Android SDK 36.

## Parametry APRS zachowane z prototypu
- Source: SP9MLI-7
- Destination/TOCALL: APEMLI
- Symbol: jogger, primary symbol table `/[ `
- AFSK test: 300 baud, MARK 1600 Hz, SPACE 1800 Hz

Ścieżka `WIDE1-1` pozostaje ustawieniem testowym; przed użyciem w HF trzeba dobrać właściwy path.
