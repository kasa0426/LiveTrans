# ライブ翻訳（中国語 → 日本語・フローティング字幕）

## 使い方
1. Android Studio で「Open」→ この LiveTrans フォルダを開く（Gradle の同期を待つ）
2. 中国語の音声モデルを入れる
   - https://alphacephei.com/vosk/models から `vosk-model-small-cn-0.22`（約42MB）をダウンロード
   - 解凍した中身（am, conf, graph などのフォルダ）を `app/src/main/assets/model-cn/` の直下に入れる
3. スマホをUSBでつないで ▶ Run（開発者オプションで USBデバッグ をオン）
4. アプリで「翻訳開始」→ 権限を3つ許可（マイク／他のアプリの上に表示／画面キャプチャ）
   - キャプチャの確認では「画面全体」を選ぶ
5. ホームに戻るので、YouTube でライブを再生 → 字幕帯が上に出る（指で上下に動かせる）
6. 止めるときはアプリを開いて「停止」

## しくみ（すべて端末内・無料）
- 音声取得：AudioPlaybackCapture（Android 10以降）
- 音声認識：Vosk 中国語モデル（オフライン）
- 翻訳：Google ML Kit 翻訳（Google翻訳のオフラインエンジン。初回だけモデルDL）
