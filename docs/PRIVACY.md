# Privacy / Конфиденциальность

IPSurf has no account requirement, advertising or analytics. Profiles keep website data, tabs, bookmarks and history on the device. Protect access keys and subscription URLs. In a server profile the server and its DNS provider can observe site names. Direct uses the device’s network address. Exit and location checks contact external services. A subscription provider receives requests to its URL. A direct request exposes the current network address.

The camera scans QR codes. Android asks for permission to install downloaded updates. The app checks the signed update feed, the APK hash and its signing certificate before asking the system installer to proceed. No VPN service is registered. Check [the manifest](../app/src/main/AndroidManifest.xml) and [the connection model](LEAKS.md).

Приложение работает без регистрации, рекламы и аналитики. Профили хранят данные сайтов, вкладки, закладки и историю на устройстве. Защищайте ключи доступа и ссылки подписок. Сервер профиля и его служба DNS могут видеть имена сайтов. В режиме «Напрямую» используется адрес сети устройства. Для проверки выхода и страны приложение обращается к внешним службам. Поставщик подписки получает запрос по её адресу. При прямом запросе ему виден адрес вашей сети.

Камера нужна для считывания QR-кодов. Установку обновлений подтверждает пользователь. Приложение проверяет подпись ленты, хеш APK и сертификат подписи. IPSurf не регистрирует службу VPN.
