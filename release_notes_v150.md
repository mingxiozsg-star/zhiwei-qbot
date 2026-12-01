## v1.5.0

### 中文

这一版只有一个主线：让挂着不掉的概率尽可能接近 100%，顺带把界面重做、把更新做进应用里。

**后台保活：修掉六个会让连接静默消失的结构性缺陷**

上一版修的是「看得见」的问题，这一版修的是「看不见」的——每一条都能单独导致挂着挂着就不回消息。

- **保活闹钟从未真正触发过**：守护进程每 20 秒续一次闹钟，而旧代码每次都按「当前时间 + 15 分钟」重排，触发点被无限往后推，那一刻永远到不了。现在对齐到绝对时间栅格，同一周期内反复调用算出同一个时刻，闹钟才会真的响。
- **守护进程死了没人知道**：`:guard` 独立进程被系统单独回收后，主进程毫无感知，双进程保活静默退化成单进程，再挂一次就真没人拉起来了。现在双向写心跳文件，主进程和守护进程互相探活、互相补位。
- **Android 12+ 后台拉起全部静默失败**：旧代码在守护进程里直接 `startForegroundService`，新系统会抛 `ForegroundServiceStartNotAllowedException`，「拉起」这个动作其实从来没成功过。现在统一改走急闹钟，由广播接收器在系统给的临时豁免窗口里拉起。
- **急唤醒会顶掉周期闹钟**：两者共用同一个 requestCode，排急唤醒时会把 15 分钟的周期闹钟覆盖掉；一次提前 return，保活就彻底断了。现在 requestCode 分离，且各自独立取消。
- **WiFi 锁丢了不会补**：巡检只检查 CPU 锁，WiFi 锁被系统单独回收时仍判「锁都在」，于是 CPU 醒着、网络早断了。现在两把锁都要在，缺一个就重新获取。
- **划掉任务后复活失效**：`onTaskRemoved` 里直接拉起前台服务同样会被 Android 12+ 拦掉，现在也改走急闹钟通道。

另外增加「假在线」巡检：连接对象还在、状态仍显示在线、但服务端早就不发数据的情况，比彻底断开更容易骗过人。现在超过心跳两倍加 60 秒没有服务端数据，就判定假在线并踢一次连接。

**内置更新**
- 应用内直接检查 GitHub Release、显示版本号与更新说明、边下边显示进度，校验签名一致后才交给系统安装器。签名不一致会删包并拒绝，避免装出无法覆盖的版本。
- 关于页也接入了更新入口。

**界面重做**
- 换掉原来的扁平淡色卡片，改为深空紫渐变背景加径向光斑，卡片带渐变描边与层次，状态灯改为呼吸动效。
- 主页重排为：配置引导卡、状态主卡、操作栏、更新卡、快捷入口。底栏重做。
- 输入框、按钮、进度条、对话框统一成一套视觉语言。

**下载**
- 正式包由 GitHub Actions 构建，签名与 1.4.0 一致，可直接覆盖安装，不需要卸载。

**官方群**
- QQ 群 1131325287

### English

One mainline this release: push the odds of staying connected as close to 100% as possible, plus a visual rebuild and in-app updates.

**Background survival: six structural defects that made the connection vanish silently**

The previous release fixed the visible ones. This one fixes the invisible ones — each of them alone is enough to stop the bot from answering after a while.

- **The keep-alive alarm never actually fired.** The guard process renewed the alarm every 20 seconds, but the old code always rescheduled it as "now + 15 minutes", pushing the trigger point forward forever — that moment never arrived. It is now aligned to an absolute time grid, so repeated calls within a cycle resolve to the same instant and the alarm really rings.
- **Nothing knew when the guard process died.** Once the `:guard` process was reclaimed on its own, the main process had no idea, and two-process survival silently degraded to one. Both sides now write heartbeat files and probe each other in both directions.
- **Every background start failed silently on Android 12+.** The guard called `startForegroundService` directly, which throws `ForegroundServiceStartNotAllowedException` on modern Android — the "revive" action had never actually worked. It now goes through an immediate alarm, letting the broadcast receiver start the service inside the system's temporary exemption window.
- **The urgent wake-up overwrote the periodic alarm.** Both shared one requestCode, so scheduling an urgent wake replaced the 15-minute alarm; one early return and keep-alive was gone for good. The requestCodes are now separate, and each is cancelled independently.
- **A lost Wi-Fi lock was never reacquired.** The check only looked at the CPU lock, so a separately reclaimed Wi-Fi lock still read as "all locks held" — the CPU stayed awake while the network was long gone. Both locks must now be held; if either is missing, it is reacquired.
- **Reviving after swiping the task away didn't work.** Starting a foreground service from `onTaskRemoved` is blocked on Android 12+ too, so it now uses the immediate-alarm path as well.

A "phantom online" check was added: the socket object still exists, the state still reads online, but the server stopped sending data long ago. That is more deceptive than a clean disconnect. After twice the heartbeat interval plus 60 seconds of silence, the connection is now treated as phantom and reset.

**Built-in updates**
- The app checks GitHub Releases directly, shows the version and notes, streams the download with live progress, and verifies the signing certificate before handing the APK to the system installer. A mismatched signature deletes the package and refuses to install, so you can never end up with a build that won't upgrade.
- The About screen has an update entry too.

**Visual rebuild**
- The flat, single-tone cards are replaced with a deep-space purple gradient, radial glows, gradient-outlined cards with real depth, and a breathing status light.
- The home screen is reorganised into: setup card, status hero, action bar, update card, quick entries. The bottom bar was rebuilt.
- Inputs, buttons, progress bars and dialogs now share one visual language.

**Download**
- Release builds come from GitHub Actions with the same signing key as 1.4.0, so this installs straight over it without uninstalling.

**Community**
- QQ group 1131325287
