# まだともる 仕様書（SPEC.md）

最終更新：2026-12-31  
公開 Web アプリ（PWA）：`v1.2.0` / Android ネイティブアプリ：`v1.1.0`（`versionCode: 3`）

---

## 1. 概要
**「公式アプリの配信が終わっても、照明はまだ灯る。」**

大光電機（DAIKO）製の Bluetooth（BLE）対応シーリングライトを、配信終了済みの公式アプリなしで操作するための **非公式・個人制作ツール「まだともる」** です。

本リポジトリには以下の2つを収録しています（リポジトリ名 `songlinerecords/daiko-light`・公開 URL・Android パッケージ名 `jp.songlinerecords.daikolight` は互換性維持のため固定）。

1. **公開 Web アプリ（PWA）**：`v1.2.0`（ルート直下の `index.html` 等）
   - 公開 URL：https://songlinerecords.github.io/daiko-light/
   - Android / Mac の Google Chrome（Web Bluetooth API）から、インストール不要で直接操作可能。
2. **Android ネイティブアプリ（ソースコード）**：`v1.1.0`（`android/` ディレクトリ）
   - 照明の MAC アドレスと 5桁セキュリティコードを端末内に直接保持し、アプリを開き直した後や Bluetooth オフ→オン後・無操作自動切断後も、デバイス選び直しなしで **1タップ高速自動再接続・操作** が可能。
   - 照明のペアリングモード電波から 5桁セキュリティコードを自動取得する機能を搭載。
   - ビルド済み APK の一般配布は行わず、ソースコードと仕様書を公開しています（開発環境があれば `./gradlew assembleDebug` でビルド可能）。

### Web 版と Android アプリ版の機能・使用感の違い

照明の操作機能（全灯・消灯・白色・暖色・暗め・保安灯・スライダー・お気に入り3枠・おやすみタイマー）は **どちらも同一** です。違いは主に接続・再接続と初期設定の仕組みにあります。

| 項目 | Web 版（Chrome / PWA） | Android アプリ版（`android/`） |
|---|---|---|
| **アプリを開き直したとき** | ページを閉じると記憶が消えるため、毎回「機器選択」が必要 | 照明のアドレスを記憶しているため、**選び直しなしで1タップ直接再接続** |
| **無操作約10秒の自動切断後** | ページを開いたままなら再接続して送信 | **1タップで直接再接続**して送信 |
| **Bluetooth オフ→オン後** | Chrome 仕様上、機器の選び直しが必要 | オフ時に古い接続を即破棄＋自動短時間再スキャンで **選び直し不要** |
| **5桁セキュリティコード設定** | 事前に調べて手入力 | ペアリングモードの電波から **ボタン1つで自動取得** |
| **画面の収まり** | 端末によっては縦スクロール発生 | 初期設定を閉じた状態で **1画面フィット** |
| **導入の手軽さ** | URL を開くだけ（Android / Mac 対応） | Android 専用・自前ビルドが必要 |

---

## 2. 対象機器・BLE プロトコル仕様（実機検証済み）

### 2.1 対象機器
- 実機確認済み機種：大光電機（DAIKO）**`DCL-38577`**（2015年製 / Bluetooth モジュール `SNL-192LD-S(BT)`）
  - ※同じ Bluetooth モジュールや通信方式を採用した他機種でも動作する可能性はありますが未確認です。
- Service UUID：`0xFFB0`（`0000ffb0-0000-1000-8000-00805f9b34fb`）
- Write Characteristic UUID：`0xFFB2`（`0000ffb2-0000-1000-8000-00805f9b34fb`、Write With Response）
- 照明側の挙動：
  - 同時接続は **1対1（1台のみ）**。接続中はアドバタイズが停止するため他端末の機器リストには表示されないが、自動切断後であれば複数端末から交互に接続・操作可能。
  - 無操作状態が約10秒続くと照明側から自動切断される。
  - セキュリティコード不一致の20バイトを送信すると即座に切断される。

### 2.2 セキュリティコード（5桁）の仕様・取得手順
- 通常時、照明は **15文字** の BLE デバイス名（`DAIKO`＋10文字）でアドバタイズしている。
- 以下の手順でペアリングモードに入ると、一時的に **20文字**（通常15文字＋末尾5桁の半角 ASCII セキュリティコード）でアドバタイズされる。
  1. 付属赤外線リモコンの **「暖色（右上）」「◄白色（中左）」「暖色►（中右）」** の3ボタンを同時に約5秒長押しする。
  2. 照明本体から **「ピピピ」** と音が鳴り、ペアリングモードに入る。
  3. BLE スキャンアプリ等で表示される20文字名の **末尾5文字（16〜20文字目）** を確認する。Android アプリ版では「📡 照明からセキュリティコードを自動取得」から自動受信・保存が可能。

### 2.3 送信パケット構造（20バイト固定）

| Byte | 項目 | 値・仕様 |
|---|---|---|
| 0〜4 | セキュリティコード | 5桁半角 ASCII 文字列（`0x20`〜`0x7E`） |
| 5 | 制御フラグ | 通常操作：`0xC0` / タイマー操作：`0x40` |
| 6 | 色温度（`color`） | `13`（昼光色 6500K）〜 `128`（昼白色）〜 `230`（電球色 2700K）。消灯・保安灯時は `13` |
| 7 | 明るさ（`light`） | `13`（100% 最明）〜 `230`（5% 最暗）、`255`（消灯・保安灯時） |
| 8 | 保安灯（`sub`） | `0`（OFF）、`1`（最暗）〜 `10`（最明） |
| 9〜13 | 予約領域 | `0x00` |
| 14 | おやすみタイマー | `0x00`（通常）、`0x02`（30分後OFF）、`0x04`（60分後OFF）、`0x01`（解除） |
| 15 | 現在時刻（時） | `0`〜`23` |
| 16 | 現在時刻（分） | `0`〜`59` |
| 17〜19 | 終端パディング | `0x00, 0x00, 0x00` |

### 2.4 UI パーセント値との変換式
- 明るさ（`0〜100%` → `light`）：`round(230 - (pct / 100) * 217)`（`100% → 13`、`0% → 230`）
- 光の色（`0〜100%` → `color`）：`round(13 + (pct / 100) * 217)`（`0% 昼光色 → 13`、`50% 昼白色 → 122`、`100% 電球色 → 230`）

### 2.5 共通操作・プリセット仕様

| 操作 | 制御フラグ | `color` | `light` | `sub` | `timerBits` | 備考 |
|---|---:|---:|---:|---:|---:|---|
| 全灯 | `0xC0` | `128` | `13` | `0` | `0` | 100%・昼白色 |
| 消灯 | `0xC0` | `13` | `255` | `0` | `0` | OFF |
| 白色 | `0xC0` | `13` | `13` | `0` | `0` | 100%・昼光色 |
| 暖色 | `0xC0` | `230` | `78` | `0` | `0` | 70%・電球色 |
| 暗め | `0xC0` | `230` | `230` | `0` | `0` | 最低明るさ・最大暖色 |
| 保安灯 | `0xC0` | `13` | `255` | `1` | `0` | 常夜灯・最暗レベル1 |
| 明るさ／光の色スライダー | `0xC0` | 変換値 | 変換値 | `0` | `0` | ドラッグ中 140ms デバウンス送信＋確定時送信 |
| お気に入り（シーン1〜3） | `0xC0` | 保存値 | 保存値 | `0` | `0` | タップで呼出、長押しで現在の明るさ・色を保存 |
| おやすみタイマー（30分） | `0x40` | `0` | `0` | `0` | `0x02` | — |
| おやすみタイマー（60分） | `0x40` | `0` | `0` | `0` | `0x04` | — |
| おやすみタイマー（解除） | `0x40` | `0` | `0` | `0` | `0x01` | — |

---

## 3. 公開 Web アプリ（PWA）仕様（`v1.2.0`）

### 3.1 ファイル構成
- ビルド不要の静的構成（HTML / CSS / JS を `index.html` 1枚に完結）
- PWA 対応：`manifest.json`（`display: "standalone"`）、`sw.js`（Network-first キャッシュ）、`icon-192.png`、`icon-512.png`

### 3.2 端末内保存データ（`localStorage`）
- `daiko_ble_sid`：5桁セキュリティコード
- `daiko_ble_prefix`：検索する BLE 名の先頭文字（既定：`DAIKO`）
- `daiko_ble_state`：直近の点灯状態・明るさ・色温度・保安灯状態
- `daiko_ble_favs`：お気に入りシーン3枠

### 3.3 既知の制限
- iOS Safari は Web Bluetooth API 非対応のため利用不可。
- ページを閉じたり再読み込みした場合、および Android 本体の Bluetooth をオフ→オンにした場合は、再度デバイスの選択が必要。

---

## 4. Android ネイティブアプリ仕様（`v1.1.0`）

### 4.1 基本構成・動作要件
- ディレクトリ：`android/`
- パッケージ名：`jp.songlinerecords.daikolight`
- アプリ表示名：`まだともる`（ヘッダー表示：`まだともる`）
- 技術構成：Kotlin / Android View（ViewBinding）/ Kotlin Coroutines / 標準 Android BLE API（`BluetoothGatt` / `BluetoothLeScanner`）
- SDK 要件：`minSdk 26`（Android 8.0 以上）/ `compileSdk 34` / `targetSdk 34` / JDK 17 / Gradle Wrapper `8.10.2`
- 権限：
  - Android 12（API 31）以上：`BLUETOOTH_SCAN`（`neverForLocation` 付与・位置情報権限不要）、`BLUETOOTH_CONNECT`
  - Android 11 以下：`BLUETOOTH`、`BLUETOOTH_ADMIN`、`ACCESS_FINE_LOCATION`
- バックアップ設定：`android:allowBackup="false"`（セキュリティコードを含むローカル設定のクラウド自動バックアップを禁止）

### 4.2 主要ソースファイル
- `android/app/src/main/java/jp/songlinerecords/daikolight/DaikoProtocol.kt`：20バイトパケット生成・％変換
- `android/app/src/main/java/jp/songlinerecords/daikolight/DaikoBleManager.kt`：BLE 接続・自動再接続・Bluetooth 状態監視・スキャン制御
- `android/app/src/main/java/jp/songlinerecords/daikolight/AppPrefs.kt`：`SharedPreferences` による端末内設定・お気に入り管理
- `android/app/src/main/java/jp/songlinerecords/daikolight/MainActivity.kt`：UI 制御・セキュリティコード自動取得ダイアログ・機器選択ダイアログ

### 4.3 BLE 接続・高速自動再接続アーキテクチャ（`DaikoBleManager.kt`）
- **スレッド安全・直列制御**：GATT 操作は `Mutex` で直列化し、`BluetoothGatt` / `WriteCharacteristic` / 各種 `CompletableDeferred` は専用ロック（`gattLock`）で保護。スキャンハンドルも `scanLock` で保護。
- **Bluetooth オフ→オン完全復帰**：`BluetoothAdapter.ACTION_STATE_CHANGED` を監視し、`STATE_TURNING_OFF` / `STATE_OFF` 受信時に古い `BluetoothGatt` を即座に `disconnect()`・`close()` して破棄。
- **1タップ直接再接続・自動リカバリー**：
  1. 接続済みなら即座に書き込み（Write With Response、API 33+ 新 API / API 32 以下旧 API の両対応）。
  2. 未接続かつ保存済み MAC アドレスがあれば `getRemoteDevice(address)` → `connectGatt(..., TRANSPORT_LE)` でスキャンを挟まず直接接続。
  3. 初回や直接接続失敗時（Bluetooth オフ→オン直後のキャッシュ不整合・`status=133` 等）は古い GATT を破棄して 250ms 待機後、自動で最大5.5秒の短時間 BLE スキャンを実行し、該当照明を再取得→アドレス更新→再接続＆送信（失敗時は350ms後に1回のみ再試行）。
- **連続操作の最適化**：送信中に新たな操作が入った場合は最新の1件のみ保持して直列送信。
- **古い GATT からの遅延コールバック遮断**：コールバック内で `gatt !== activeGatt` を判定し、古い接続からの切断通知が新しい接続を破壊しないよう保護。

### 4.4 画面・UI 仕様（`MainActivity.kt` / `activity_main.xml`）
- ダーク基調（背景 `#0B1120` / カード `#162033` / アクセント `#38BDF8`）。
- **1画面フィット設計**：初期設定カードを閉じた通常利用時は縦スクロールが発生しないコンパクト配置。スライダー操作中の縦スクロール誤発火防止（`requestDisallowInterceptTouchEvent`）、設定開閉時の自動スクロール調整を実装。
- **セキュリティコード自動取得**：初期設定の「📡 照明からセキュリティコードを自動取得」から最大60秒のカウントダウン付きダイアログを開き、20文字名を受信した瞬間に半角5桁 ASCII 検証のうえ、コード・機器名・MAC アドレスを自動保存して設定を閉じる。
- **機器選択**：右上「機器選択」ボタンから周囲の BLE 機器をリアルタイムスキャンし、`namePrefix` 一致機器を `★` 付きで上位表示。選択すると即座に保存＆接続確認。

### 4.5 端末内保存データ（`SharedPreferences`: `daiko_light_prefs`）
- `sid`：5桁セキュリティコード
- `name_prefix`：検索する BLE 名の先頭文字（既定：`DAIKO`）
- `device_address` / `device_name`：記憶中の照明の MAC アドレス・名称
- `state_*`：直近の点灯状態・明るさ・色温度・保安灯状態
- `fav_0_*`〜`fav_2_*`：お気に入りシーン3枠

---

## 5. Android アプリのビルド・インストール手順

### 5.1 必要な環境
- **JDK 17**
- **Android SDK**（`platforms;android-34`、`build-tools;34.0.0`）
  - Android Studio を入れている場合はそのまま利用できます。

### 5.2 方法A：コマンドラインからビルド（最速）
```bash
git clone https://github.com/songlinerecords/daiko-light.git
cd daiko-light/android

# 環境変数 ANDROID_HOME（または ANDROID_SDK_ROOT）が未設定の場合は local.properties を作成
# 例 (macOS): echo "sdk.dir=$HOME/Library/Android/sdk" > local.properties

./gradlew assembleDebug
```

ビルドが成功すると、以下のパスに APK が生成されます。
- `android/app/build/outputs/apk/debug/app-debug.apk`

USB デバッグを有効にした Android 端末へインストールする場合：
```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### 5.3 方法B：Android Studio からビルド
1. Android Studio で `daiko-light/android` フォルダを開く
2. Gradle Sync 完了後、USB 接続した Android 端末を選択して **Run（▶）** を押す（またはメニュー `Build > Build APK(s)`）

---

## 6. プライバシー・免責事項
- 5桁セキュリティコード・照明アドレス・お気に入り設定はすべて利用者の端末内にのみ保存され、外部サーバーへ送信されません。
- 本リポジトリのツールおよびソースコードは個人制作の非公式なものであり、大光電機株式会社とは一切関係ありません。
- 実機検証は `DCL-38577` のみで行っています。ビルド・ご利用は自己責任でお願いします。
