<img src="docs/icon.png" width="128" alt="不便なカメラのアイコン">

# 不便なカメラ（Android 版）

写真の勉強のための、**すべて手動**のカメラアプリです。

自動露出・オートフォーカス・オートホワイトバランスはありません。ISO・シャッタースピード・ホワイトバランス・ピントを自分で決めて、露出計を見ながら撮ります。わざと「不便」にして、露出の考え方を身につけるのが目的です。

iPhone 版：[fuben-camera-ios](https://github.com/kamemamo/fuben-camera-ios)

<img src="docs/screenshot.png" width="300" alt="撮影画面：プレビューの下に露出計・F値と EV・ISO などの項目。タップした所に、測った明るさとゾーンの札が出ている">

タップした所で明るさを測り、+1.8 段・ゾーン VII と出ているところです。

## できること

### 露出
- **ISO とシャッタースピードは連動しません**：1/3 段ずつ、どちらも自分で決めます（M モードと同じ）。シャッタースピードは最長 1 秒です。
- **露出計**：−3〜+3 EV のバーで、適正（18% グレー）から何段ずれているかを出します。
- **測り方**：平均・中央重点・スポットを、露出計の横のボタンで切り替えます。
- **タップした所で測る**：何段明るいかと、ゾーンシステムのゾーン（0〜X）を出します。白飛び・黒つぶれも知らせます。
- **F 値と露出値（EV）**：F 値（固定）、設定の EV、被写体の EV を出します。
- **ヒストグラム**：赤・緑・青を重ねて、プレビューの左上に出します。

### 色とピント
- **ホワイトバランス**：2500〜9000K で決めます。WB を選んでプレビューの白い所をタップすると、そこを白に合わせます（色温度とティント）。
- **ピント**：スライダーで手動で合わせます。ピントを選んでタップすると、そこに一度だけ合わせて固定します。

### そのほか
- 背面と前面のカメラの切り替え（背面に使えるレンズが 2 つ以上ある端末では、レンズの切り替えも出ます）
- 保存形式：**JPEG・RAW（DNG）・RAW+JPEG**。写真は `DCIM/ProCam` に保存します。
- シャッター音（標準のカメラと同じ音。消す設定はありません）

ビデオはありません。画面は縦向きだけです。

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
| `app/src/main/java/com/mamoru/procam/CameraController.kt` | Camera2 でのカメラ制御、手動の値の固定、露出計・ヒストグラム、タップでの WB とピント、撮影と保存 |
| `app/src/main/java/com/mamoru/procam/MainActivity.kt` | 画面（Jetpack Compose） |
| `app/src/main/java/com/mamoru/procam/ExposureScale.kt` | ISO・シャッタースピードの段階と、露出値の計算 |
| `app/src/main/res/drawable/ic_launcher_*.xml` | アイコン（ベクター） |
