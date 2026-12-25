# NightWatch

[Русский](#русский) · [English](#english)

## Русский

NightWatch превращает запасной Android-телефон в ночной регистратор. Он сохраняет звук или видео со звуком, отмечает пики шума и даёт открыть записи с отметками времени в веб-архиве.

### Как всё началось

Я долго пытался договориться с соседями, которые любили гудеть по ночам. Стоило мне постучать, как становилось тише мышей. На лестнице даже обычное «здравствуйте» у них, похоже, было в беззвучном режиме. А когда удавалось поговорить, никто, конечно, не шумел. Так появился NightWatch. Теперь утром можно открыть запись с датой и временем и обсудить, что было слышно, пока я ещё не дошёл до их двери.

### Как получить предупреждение о 2 ГБ на основной телефон

1. **На телефоне, который будет записывать**, откройте NightWatch → **Настройки** → **Уведомления ntfy** и включите **Отправлять push в ntfy**.
2. В поле **Адрес сервера ntfy** оставьте `https://ntfy.sh`. Нажмите **Сгенерировать случайное сложное имя** и скопируйте значение из поля **Имя топика**. Для обычного топика на `ntfy.sh` оставьте поле токена пустым. Для закрытого топика укажите токен с правом публикации, а на основном телефоне войдите с учётными данными, у которых есть право чтения. У обычного топика нет контроля доступа, поэтому храните его имя как пароль. [Документация ntfy о топиках и доступе](https://docs.ntfy.sh/publish/#authentication)
3. **На основном телефоне** установите ntfy для Android или iPhone, разрешите ему показывать уведомления, нажмите **+** и подпишитесь на тот же топик на том же сервере. Для публичного сервера имя топика вводится отдельно, без `https://ntfy.sh/`. [Мобильное приложение ntfy](https://docs.ntfy.sh/subscribe/phone/)
4. Заблокируйте экран основного телефона и **на регистраторе** нажмите **Отправить тестовое уведомление**. Убедитесь, что оно пришло, прежде чем оставлять запись на ночь. На Android при задержках проверьте, не выключены ли уведомления для ntfy, и включите **Instant delivery**, если этот переключатель есть в вашей версии ntfy. [Документация о доставке на Android](https://docs.ntfy.sh/subscribe/phone/#instant-delivery)

Обоим телефонам нужен доступ к серверу ntfy. С `ntfy.sh` они могут быть в разных сетях. Тот же переключатель включает уведомления о пиках шума, но их расписание не влияет на предупреждение о месте. Когда на регистраторе останется **2 ГБ или меньше**, NightWatch отправит текстовое уведомление. Сами записи хранятся на регистраторе и доступны в его веб-архиве.

Начиная с NightWatch 1.0.2, ntfy показывает заголовок **«NightWatch: мало места для записей»** и свободный объём обычным текстом. После обновления повторите проверку из шага 4. [Формат сообщений ntfy](https://docs.ntfy.sh/publish/#publish-as-json)

При ошибке **401** проверьте, что токен действующий и создан на том сервере ntfy, который указан в NightWatch. В версии 1.0.3 поле принимает сам токен и строку с префиксом `Bearer`. При **403** проверьте право аккаунта на публикацию в топик. [Создание токена ntfy](https://docs.ntfy.sh/publish/#access-tokens)

Чтобы настроить кадр, откройте **Превью камеры** на главном экране в режиме «Видео + звук». Закройте превью и нажмите **Начать запись**.

### Ежедневная запись по расписанию

На записывающем телефоне откройте **Настройки → Расписание записи**. Установите начало и окончание, включите расписание и при необходимости нажмите **Активировать расписание**, чтобы выдать разрешения Android. Например, **23:00–07:00** означает запись с 23:00 до 07:00 следующего дня, каждый день по местному времени этого телефона.

В веб-архиве откройте **Расписание записи**, измените время или выключите расписание и нажмите **Сохранить расписание**. Пока расписание включено, запуском и остановкой управляет оно. Между сеансами веб-архив остаётся доступным, если веб-сервер включён. После перезагрузки или обновления APK снова откройте NightWatch на записывающем телефоне для доступа к камере и микрофону. [Ограничения фонового запуска Android](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)

NightWatch использует русский интерфейс при русском языке системы, для остальных языков — английский. Веб-архив выбирает язык по настройкам браузера.

### Управление архивом

В **Настройках → Автоочистка по возрасту записей** выберите частоту проверки (ежедневно, раз в 3 дня или раз в неделю) и срок хранения (1, 3, 7, 14, 30, 60 или 90 дней). По умолчанию функция выключена. Возраст считается с конца записи. Android может отложить фоновую проверку.

В веб-архиве отметьте нужные файлы или нажмите **Выбрать всё**. Выбор охватывает и записи за кнопкой «Показать ещё». Нажмите **Удалить** и проверьте количество и размер файлов перед подтверждением. Массовое удаление и автоочистка пропускают текущую запись и записи со звездой ★.

Архив циклический. Когда он превышает заданный лимит или на накопителе остаётся меньше 512 МБ, NightWatch удаляет самые старые незащищённые сегменты. Если запись важна, скачайте её или отметьте звёздочкой в веб-архиве.

### Тишина и планы на обновление

Соблюдайте закон о тишине. В Казахстане за бытовой шум, который мешает отдыху с **22:00 до 09:00**, предусмотрена ответственность по статье 437 КоАП РК. Уважайте частную жизнь соседей и передавайте только материалы, относящиеся к обращению. Запись помогает показать, что было слышно и когда. Пики в приложении измеряются в dBFS и не заменяют замер шумомером. [Статья 437 на gov.kz](https://www.gov.kz/article/694?lang=ru)

В одном из следующих обновлений планирую подготовку материалов для обращения через официальное приложение **«102»** в Казахстане. Можно будет выбрать фрагменты и собрать их вместе с датой, временем и кратким описанием. Хочу также проверить, получится ли передать этот пакет прямо в «102» с вашего подтверждения. Пока записи можно скачать из веб-архива и прикрепить вручную. [МВД Казахстана о приложении «102»](https://www.gov.kz/org/qriim/press/news/details/1309196?lang=ru)

## English

NightWatch turns a spare Android phone into an overnight recorder. It saves audio or video with sound, marks noise peaks, and lets you review timestamped recordings in a web archive.

### How it started

I spent a long time trying to reason with neighbors who liked making noise at night. The moment I knocked, they went quiet as mice. Even a simple hello on the stairs seemed to be on mute. On the rare occasion we did talk, nobody had made a sound, of course. So I built NightWatch. Now I can pull up a timestamped recording in the morning and talk about what was audible before I reached their door.

### Get the 2 GB alert on your main phone

1. **On the recording phone**, open NightWatch → **Settings** (`Настройки`) → **ntfy notifications** (`Уведомления ntfy`) and turn on **Send push notifications to ntfy** (`Отправлять push в ntfy`).
2. Leave **ntfy server address** set to `https://ntfy.sh`. Use **Generate a random topic name** (`Сгенерировать случайное сложное имя`) and copy the value from **Topic name** (`Имя топика`). Leave the token blank for a regular topic on `ntfy.sh`. For a protected topic, use a token with publish access and sign in on your main phone with credentials that have read access. Regular topics have no access controls, so treat the topic name like a password. [ntfy topic and authentication docs](https://docs.ntfy.sh/publish/#authentication)
3. **On your main phone**, install ntfy for Android or iPhone, allow notifications, tap **+**, and subscribe to the same topic on the same server. For the public server, enter the topic name by itself, without `https://ntfy.sh/`. [ntfy mobile app](https://docs.ntfy.sh/subscribe/phone/)
4. Lock your main phone, then tap **Send test notification** (`Отправить тестовое уведомление`) **on the recording phone**. Make sure the alert comes through before leaving the recorder running overnight. If delivery is delayed on Android, check that notifications are allowed and enable **Instant delivery** if your ntfy app offers the switch. [ntfy Android delivery docs](https://docs.ntfy.sh/subscribe/phone/#instant-delivery)

Both phones need to reach the ntfy server. With `ntfy.sh`, they can be on different networks. The same switch enables noise alerts, but their schedule has no effect on the storage alert. When free storage on the recorder drops to **2 GB or less**, NightWatch sends a text notification. The recordings stay on the recording phone and are available in its web archive.

Starting with NightWatch 1.0.2, ntfy displays the title **“NightWatch: мало места для записей”** (“NightWatch: recording storage is low”) and the remaining space as readable text. After updating, repeat the check in step 4. [ntfy message format](https://docs.ntfy.sh/publish/#publish-as-json)

For **401**, check that the token is valid and was issued by the same ntfy server you entered in NightWatch. Version 1.0.3 accepts a bare token or a pasted `Bearer` value. For **403**, check that the account can publish to the topic. [Creating an ntfy access token](https://docs.ntfy.sh/publish/#access-tokens)

To frame the shot, open **Camera preview** (`Превью камеры`) on the main screen in video-and-audio mode. Close the preview and tap **Start recording** (`Начать запись`).

### Daily recording schedule

On the recording phone, go to **Settings → Recording schedule**. Set the start and stop times, turn on the schedule, and tap **Activate schedule** if Android permissions are needed. For example, **23:00–07:00** records from 11 p.m. to 7 a.m. the next day, every day in the recording phone’s local time.

Open **Recording schedule** in the web archive to adjust the times or turn off the schedule, then tap **Save schedule**. While enabled, the schedule controls recording. The web archive stays available between sessions if the web server is enabled. After a reboot or APK update, open NightWatch again on the recording phone to restore camera and microphone access. [Android background-start restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)

NightWatch uses Russian when the system language is Russian and English for other system languages. The web archive follows the browser language.

### Managing recordings

In **Settings → Automatic cleanup**, choose how often to check (daily, every 3 days or weekly) and how long to keep recordings (1, 3, 7, 14, 30, 60 or 90 days from the end of each recording). Cleanup is off by default. Android may delay background checks.

In the web archive, check individual files or use **Select all** to include files beyond the first page. Tap **Delete** and review the file count and size before confirming. Bulk deletion and scheduled cleanup skip active and starred recordings.

The archive rotates automatically. If it grows beyond the configured limit or the device has less than 512 MB free, NightWatch deletes the oldest unprotected segments first. Download anything you want to keep or mark it with a star in the web archive.

### Quiet hours and future plans

Follow local quiet-hours laws. In Kazakhstan, Article 437 of the Code of Administrative Offences covers household noise that disturbs people’s rest from **10 p.m. to 9 a.m.** Respect other people’s privacy and share only material relevant to your report. Recordings help show what was audible and when. The app’s dBFS readings do not replace measurements taken with a sound level meter. [Article 437 on gov.kz](https://www.gov.kz/article/694?lang=en)

In a future update, I plan to help you prepare a report for Kazakhstan’s official **102** police app. You’ll be able to pick clips and bundle them with dates, times, and a short description. I also want to see whether that bundle can be handed directly to 102 for you to review and submit. For now, you can download recordings from the web archive and attach them yourself. [Kazakhstan’s Ministry of Internal Affairs on the 102 app](https://www.gov.kz/org/qriim/press/news/details/1309196?lang=ru)
