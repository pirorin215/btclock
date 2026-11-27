# bikeclock_esp32 プロジェクト - エージェントへの指示

## 自動ビルドルール（必須）

**重要:** Arduinoコード（`.ino`, `.cpp`, `.h`ファイル）を変更した場合、**必ず直後にビルドを実行すること。**

### 手順

1. **`bikeclock.h` の `FIRMWARE_VERSION_PATCH` を1つ増やす**
2. **即座にビルドを実行**: `bash compile.sh`
3. ビルド結果をユーザーに報告する（成功・失敗問わず）

### ビルド結果の報告形式

**成功時:**
- ✅ ビルド成功
- Flash使用量 / RAM使用量を表示
- 生成されたファームウェアバイナリ（`build/bikeclock_esp32.ino.bin`）のパスを表示

### 書き込み

**エージェント書込可**（2026-09-19 ユーザー決定）: ビルド成功後、エージェントが
`sh upload.sh` を実行してよい。書き込み先は開発用ボードのポート（常設開発ポートは
2026-10-18 USB再編で廃止 — 接続時に明示）に限る。禁止ポート（HIDEF1 / 1401=medicine）は
親 §8 の保護ルールがそのまま適用される。

## プラットフォーム情報

- **ボード**: ESP32-S3 SuperMini (ESP32S3FH4R2)
- **FQBN**: `esp32:esp32:esp32s3:CDCOnBoot=cdc,PartitionScheme=min_spiffs`（`common.sh` で定義）
- **個別デバイス名オプション**: `UNIT_NAME=Living sh compile.sh` のように指定すると BLE デバイス名 `BikeClock-<UNIT_NAME>` を埋め込める（英数字・ハイフン・アンダースコアのみ）。
