# VAD proxy (Whisper の幻覚対策)

Whisper は、話し声のない区間(無音、車内の騒音など)に、ありもしない文章を作ります
(「ご視聴ありがとうございました」「ん」の連続、数字の羅列など)。mlx-audio の
`/v1/audio/transcriptions` には、VAD(音声区間検出)も、再試行(temperature fallback)もなく、
30 秒固定の窓で処理します。そのため、騒音を含む窓では、話し声ごと失われることもあります。

この中継サーバーは、アップロードされた音声に Silero VAD(faster-whisper 同梱の ONNX)をかけ、
**話している区間だけ**を、短い断片(最大 28 秒)にして、本来の Whisper サーバーへ送ります。
返ってきた結果に時刻を戻して、同じ `verbose_json` の形で返します。Amuless の Whisper URL を、
この中継サーバーに向けるだけで使えます(アプリの変更は不要です)。

## 実測(2026-11-26、同じ 15 分の実録音、turbo モデル)

| 方法 | 結果 | 時間 |
|---|---|---|
| mlx-audio に直接 | 話し声のない最初の約 4 分が、定型文だらけ | 約 4 分/ファイル(スマホ側の処理を含む間隔) |
| この中継サーバー経由(mlx-audio) | 定型文なし、話し声は文になる | 17 秒 |
| PC の faster-whisper + VAD | 定型文なし、精度は最良 | 3 秒(RTX 4060) |

mlx-audio の精度は、faster-whisper より少し落ちます(聞き間違いが少し増えます)。

## Mac への導入

```sh
cd ~/omi-local            # 好きな場所でよい
python3.12 -m venv .venv-vad
.venv-vad/bin/pip install -r requirements.txt
UPSTREAM=http://127.0.0.1:8000/v1 .venv-vad/bin/uvicorn vad_proxy:app --host 0.0.0.0 --port 8001
```

- `UPSTREAM` は、mlx-audio サーバーの `/v1` までの URL です(同じ Mac なら 127.0.0.1)。
- Amuless の設定で、Whisper の URL を、`http://<Mac の Tailscale アドレス>:8001/v1` に変えます。
- 常時起動したい場合は、mlx-audio と同じく、launchd の LaunchAgent にします
  (`WorkingDirectory` を、このフォルダに指定してください)。

## 調整できる環境変数

| 名前 | 既定 | 意味 |
|---|---|---|
| `UPSTREAM` | `http://127.0.0.1:8000/v1` | 本来の Whisper サーバー |
| `MAX_PIECE_S` | 28 | 1 回に送る断片の最大秒数(Whisper の窓 30 秒の内側) |
| `JOIN_GAP_S` | 6 | この秒数以内の無音は、同じ断片につなぐ(短く切りすぎると精度が落ちる) |
| `PAD_S` | 0.6 | 断片の前後に残す余白 |
| `VAD_THRESHOLD` | 0.5 | 大きいほど、話し声として拾いにくい |
| `VAD_MIN_SILENCE_MS` | 500 | 無音と判定する最小の長さ |

## 制限

- 一度に 1 つの音声だけを処理します(上流が GPU 1 つのため)。
- 小さな声や、遠い声は、VAD で落ちることがあります。落ちすぎるときは、`VAD_THRESHOLD` を下げてください。
- このフォルダには、アドレスやトークンは入っていません。上流の URL は、環境変数で渡します。
