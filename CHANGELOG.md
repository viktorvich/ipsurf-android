# IPSurf for Android

## 0.5.6 · 20

- Server profiles reject empty links and the direct profile marker, including pending and refreshed access. Confirming a replacement after a failed trial now updates the selected server.
- При пустом списке серверов профиль сохраняет прежний доступ. Повреждённая запись сервера не включает прямое подключение. После неудачной проверки кнопка «Заменить всё равно» обновляет ключ выбранного сервера.

## 0.5.5 · 19

- The connection shield now has a 44 dp touch target, up from 26 dp.
- Увеличили область нажатия на щит «Соединение» в адресной строке с 26 до 44 dp.

## 0.5.4 · 18

- In-app updates verify the signed feed, APK digest and signing certificate. Android asks before installation.
- В приложении появилась проверка обновлений. Перед установкой IPSurf сверяет подпись ленты, хеш APK и сертификат.

## 0.5.0–0.5.3

- Profiles retain their site data when switching servers. Keys and subscriptions have a shared catalog. Direct is a separate profile. A subscription refresh preserves the previously accepted exit for an active server.
- Вкладки и данные сайтов остаются в профиле при смене сервера. Появились общий каталог, подписки и профиль «Напрямую». При обновлении подписки сохраняется подтверждённый адрес выхода активного сервера.
