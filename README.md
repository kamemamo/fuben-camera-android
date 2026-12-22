<img src="docs/icon.png" width="128" alt="不便なカメラのアイコン">

# 不便なカメラ（Android 版）

写真の勉強のための、**すべて手動**のカメラアプリです。

自動露出・オートフォーカス・オートホワイトバランスはありません。ISO・シャッタースピード・ホワイトバランス・ピントを自分で決めて、露出計を見ながら撮ります。わざと「不便」にして、露出の考え方を身につけるのが目的です。

iPhone 版：[fuben-camera-ios](https://github.com/kamemamo/fuben-camera-ios)

<img src="docs/screenshot.png" width="300" alt="撮影画面：プレビューの下に露出計と F値・EV、左右の下の角にシャッタースピードと ISO の円弧のダイヤル">

露出計が、適正より 0.4 段明るいと出しているところです。真ん中の線は水準器です。

## できること

### 露出
- **ISO とシャッタースピードは連動しません**：1/3 段ずつ、どちらも自分で決めます（M モードと同じ）。シャッタースピードは最長 1 秒です。
- **露出計**：−3〜+3 EV のバーで、適正（18% グレー）から何段ずれているかを出します。
- **測り方**：平均・中央重点・スポットを、露出計の横のボタンか「設定」で切り替えます。
- **タップした所で測る**：何段明るいかと、ゾーンシステムのゾーン（0〜X）を出します。白飛び・黒つぶれも知らせます。
- **F 値と露出値（EV）**：F 値（固定）、設定の EV、被写体の EV を出します。

### 色とピント
- **ホワイトバランス**：色温度を 2500〜9000K のあいだで決めます。
- **ティント**：緑〜マゼンタのずれを −150〜+150 で決めます。マイナスで緑、プラスでマゼンタに寄ります。
- **グレーと比べる**：「色」を選んで白かグレーの物をタップすると、写った色と、同じ明るさのグレーが並びます。2 つの境目が見えなくなるまでダイヤルを回して合わせます。青〜黄と緑〜マゼンタの、どちらにどれだけ寄っているかも出ます。「合わせる」を押すと、色温度とティントをまとめて決めます。
- **ピント**：左のダイヤルで大まかに、右のダイヤルで細かく、手動で合わせます。「ピント」を選んでタップすると、そこに一度だけ合わせて固定します。

### 操作と表示
- **左右の円弧のダイヤル**：画面の下の角にある円弧を、親指でなぞって値を変えます。「露出」「色」「ピント」を切り替えると、左右で動かす項目が変わります（露出は左が SS、右が ISO。色は左がティント、右が色温度）。
- グリッド、水準器、ヒストグラム、ピーキング（「設定」で切り替えます）
- 縦向きと横向きの両方の画面
- 音量ボタンでもシャッターを切れます。
- 背面と前面のカメラの切り替え（背面に使えるレンズが 2 つ以上ある端末では、レンズの切り替えも出ます）
- 最後に撮った写真を小さく出します。押すと写真のアプリで開きます。

### 保存
- 保存形式：**JPEG・RAW（DNG）・RAW+JPEG**。写真は `DCIM/ProCam` に保存します。
- シャッター音（標準のカメラと同じ音。消す設定はありません）

ビデオはありません。iPhone 版にあるカメラコントロール、HEIF、「処理を最小にする」は、Android 版にはありません。

## 必要なもの

- Android 10（API 29）以降
- Camera2 の **MANUAL_SENSOR** に対応したカメラ（ISO とシャッタースピードを手で決めるのに必要です）。WB の手動には MANUAL_POST_PROCESSING、RAW には RAW への対応が要ります。
- ビルドには JDK 17 と Android SDK（Android Studio に入っているもので足ります）

OPPO の CPH2557（Android 14）で動かしています。この端末では、背面の超広角はメーカーのカメラアプリ専用で、ほかのアプリからは使えません。

## ビルドのしかた

Android Studio でこのフォルダを開いて実行するか、コマンドで次のようにします。`local.properties` に Android SDK の場所（`sdk.dir=...`）を書いておきます（Android Studio で開くと自動で作られます）。

```bash
./gradlew installDebug
```

JDK が見つからないときは、Android Studio に入っている JDK を指定します（macOS の例）。

```bash
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
```

## ファイルの構成

| ファイル | 中身 |
|---|---|
| `app/src/main/java/com/mamoru/procam/CameraController.kt` | Camera2 でのカメラ制御、手動の値の固定、露出計・ヒストグラム・ピーキング、色の測定と WB の合わせ、タップでのピント、撮影と保存 |
| `app/src/main/java/com/mamoru/procam/MainActivity.kt` | 画面（Jetpack Compose） |
| `app/src/main/java/com/mamoru/procam/ArcDial.kt` | 円弧のダイヤル |
| `app/src/main/java/com/mamoru/procam/GrayComparison.kt` | 写った色とグレーを比べるパネル |
| `app/src/main/java/com/mamoru/procam/Level.kt` | 水準器 |
| `app/src/main/java/com/mamoru/procam/ExposureScale.kt` | ISO・シャッタースピードの段階と、露出値の計算 |
| `app/src/main/res/drawable/ic_launcher_*.xml` | アイコン（ベクター） |
