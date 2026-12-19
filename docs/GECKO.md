# Что меняется при удалении одной настройки

Замер на arm64 AVD Android 16, GeckoView 162.0.20261214154921 из установленного лабораторного release e0d21e82. Команда и изоляция описаны в [TESTING](TESTING.md). Тест запускает собственную сессию GeckoView. Это позволяет отличить поведение движка от защиты документа и от проверки выхода приложения.

В контрольной группе локальная страница получила Asia/Tashkent, secure context и доступ к декларациям MediaKeys и requestMediaKeySystemAccess. Её тестовый HTTPS CONNECT пришёл на локальный прокси. Дополнительных запросов к этому прокси за окно наблюдения не было. Проба повторена на новом профиле для каждого из 98 имён. Исключалось ровно одно имя. Ни один CONNECT прокси не обслуживал. У стенда не было доступа к внешней сети.

| Убрано | Отличие от контроля |
|---|---|
| MOZ_REMOTE_SETTINGS_DISABLED | 9 дополнительных запросов к прокси |
| TZ | Europe/Moscow |
| network.proxy.type | Нет тестового CONNECT на прокси |
| network.proxy.ssl | Нет тестового CONNECT на прокси |
| network.proxy.ssl_port | Нет тестового CONNECT на прокси |
| network.webtransport.enabled | Доступен WebTransport |
| network.connectivity-service.enabled | 2 дополнительных запроса к прокси |
| dom.push.enabled | Доступен PushManager |
| dom.gamepad.enabled | Доступен getGamepads |
| geo.enabled | Доступна geolocation |
| media.peerconnection.enabled | Доступны mediaDevices и RTCPeerConnection |
| media.navigator.enabled | Доступен mediaDevices |
| security.webauth.webauthn | Доступен PublicKeyCredential |

Для оставшихся 85 имён, включая network.proxy.failover_direct и media.eme.enabled, отличий в этой пробе не обнаружено. Полное множество определяется полями env и prefs файла [gecko.json](../app/src/main/assets/gecko.json) плюс TZ, network.proxy.http_port и network.proxy.ssl_port за вычетом таблицы.

Тест наблюдает только перечисленные в PrefTest API, один HTTPS-ресурс и обращения к локальному прокси в течение секунды после начала скрипта. Потеря сигнала на прокси сама по себе не доказывает прямое соединение. Отсутствие отличия не означает, что параметр избыточен. В частности, здесь нет фонового обновления компонентов, реальной ошибки работающего сервера, ответа Alt-Svc, запуска DRM или попытки входа с passkey. Для этих случаев нужны отдельные пробы. Встроенный тест страницы проверяет также действие shield.js.
