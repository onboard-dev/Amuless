# Whisper サーバー(VAD つき、Amuless 用)

Whisper は、話し声のない区間(無音、車内の騒音など)に、ありもしない文章を作ります
(「ご視聴ありがとうございました」「ん」の連続、数字の羅列など)。mlx-audio の
`/v1/audio/transcriptions` には、VAD(音声区間検出)も、再試行(temperature fallback)もなく、
30 秒固定の窓で処理します。そのため、騒音を含む窓では、話し声ごと失われることもあります。

このサーバーは、OpenAI 互換の `/v1/audio/transcriptions` を提供し、2 つのバックエンドを選べます(`BACKEND`)。

- `local`(既定): faster-whisper を、このプロセスの中で動かします。Apple Silicon の CPU(int8)で十分速く、
  15 分の録音が、turbo モデルで約 16 秒です(VAD で、話し声だけが残るため)。mlx-audio は不要です。
- `upstream`: 下記のとおり、話し声だけを切り出して、別の OpenAI 互換サーバー(mlx-audio など)へ送ります。

`upstream` の動きは、次のとおりです。アップロードされた音声に Silero VAD(faster-whisper 同梱の ONNX)をかけ、
**話している区間だけ**を、短い断片(最大 28 秒)にして、本来の Whisper サーバーへ送ります。
返ってきた結果に時刻を戻して、同じ `verbose_json` の形で返します。Amuless の Whisper URL を、
この中継サーバーに向けるだけで使えます(アプリの変更は不要です)。

## Amuless の生の録音(`.bin`)を直接受け取る

アプリは、起動時に `GET /v1/amuless` でこのサーバーを見分け、対応していれば、スマホでのデコードと
16 kHz 変換を省いて、生の Opus の `.bin`(約 2.4MB/15 分)を、そのまま送ります(WAV は約 29MB)。
サーバー側のデコードは、15 分の録音で約 5 秒です。スマホは、約 2 分かかっていました。
形式は、`[4 バイトの長さ(リトルエンディアン)][Opus のパケット]` の繰り返しです。
対応していないサーバー(mlx-audio など)には、これまでどおり WAV を送ります。

## 実測(2026-11-26、同じ 15 分の実録音、turbo モデル)

| 方法 | 結果 | 時間 |
|---|---|---|
| mlx-audio に直接 | 話し声のない最初の約 4 分が、定型文だらけ | 約 4 分/ファイル(スマホ側の処理を含む間隔) |
| `upstream`(mlx-audio turbo) | 定型文なし、聞き間違いが少し多い | 17 秒 |
| `local`(faster-whisper turbo、M1 の CPU) | 定型文なし、**mlx-audio より正確**(3年生・領収書など) | 16〜22 秒 |
| `local`(faster-whisper large-v3、M1 の CPU) | 単語は正確な場面もあるが、文が落ちる場面もある | 49 秒 |
| PC の faster-whisper + VAD | 定型文なし、精度は最良 | 3 秒(RTX 4060) |

同じ turbo モデルでも、mlx-audio は、faster-whisper より聞き間違いが多いです(温度の再試行などがないため)。mlx-audio の large-v3 は、断片によっては意味のない文字列を出しました。

## Mac への導入

```sh
cd ~/omi-local            # 好きな場所でよい
python3.12 -m venv .venv-vad
.venv-vad/bin/pip install -r requirements.txt
.venv-vad/bin/uvicorn vad_proxy:app --host 0.0.0.0 --port 8001
```

- 初回のリクエストで、モデル(約 1.6GB)を Hugging Face から取得します。事前に取得する場合は、
  `python -c "from huggingface_hub import snapshot_download as d; d('deepdml/faster-whisper-large-v3-turbo-ct2')"`。
- `BACKEND=upstream` で動かす場合は、`UPSTREAM`(mlx-audio の `/v1` までの URL)も指定します。
- Amuless の設定で、Whisper の URL を、`http://<Mac の Tailscale アドレス>:8001/v1` に変えます。
- 常時起動したい場合は、mlx-audio と同じく、launchd の LaunchAgent にします
  (`WorkingDirectory` を、このフォルダに指定してください)。

## 調整できる環境変数

| 名前 | 既定 | 意味 |
|---|---|---|
| `BACKEND` | `local` | `local`(faster-whisper)または `upstream`(別サーバーへ中継) |
| `WHISPER_MODEL` | `deepdml/faster-whisper-large-v3-turbo-ct2` | `local` のモデル(large-v3 は `Systran/faster-whisper-large-v3`) |
| `WHISPER_DEVICE` / `WHISPER_COMPUTE` / `WHISPER_THREADS` | `cpu` / `int8` / `4` | `local` の実行設定 |
| `UPSTREAM` | `http://127.0.0.1:8000/v1` | `upstream` のときの、本来の Whisper サーバー |
| `MAX_PIECE_S` | 28 | (`upstream` のみ)1 回に送る断片の最大秒数(Whisper の窓 30 秒の内側) |
| `JOIN_GAP_S` | 6 | (`upstream` のみ)この秒数以内の無音は、同じ断片につなぐ(短く切りすぎると精度が落ちる) |
| `PAD_S` | 0.6 | (`upstream` のみ)断片の前後に残す余白 |
| `VAD_THRESHOLD` | 0.5 | 大きいほど、話し声として拾いにくい |
| `VAD_MIN_SILENCE_MS` | 500 | 無音と判定する最小の長さ |

## ログ

`~/omi-local/vadproxy.log` に、`%(asctime)s` 形式で出ます。`POST /v1/audio/transcriptions` の 1 リクエストにつき、次の 2 行です。

- `recv: 1.6 MB in 12.3s (0.13 MB/s) file=<filename>` : 本文の**受信だけ**の時間です(最初の本文チャンクから最後のチャンクまで)。集計用に、この書式は変えないでください。0.1 秒より短い受信では、速度の計算に 0.1 秒の下限を使います。
- `done in 22s: 20 segments (...)` : ハンドラ開始後の、デコード + ロック待ち + VAD + 文字起こしの合計です。**受信時間は含みません**(Starlette が本文を読み終えてからハンドラが始まるため)。受信は `recv:` 行だけが測ります。集計は、受信 = `recv:` の合計、文字起こし = `done in` の合計で、重複はありません。

`file=` は、本文の先頭に入っているファイル名で、取れないときは `-` です。

## hotwords(保留中)

`hotwords.txt`(1 行 1 語、`#` はコメント)があれば、`local` 経路の faster-whisper に `hotwords=` として渡します。
ファイルの更新時刻を、リクエストごとに確認し、変わっていれば再読み込みして、`hotwords: N words` をログに出します。
ファイルがない場合や空の場合は、何もしません。`upstream` 経路には、効きません。

**現在は使っていません(保留)。** 2026-11-28 に、実際の 15 分の録音で、185 語を使って比べたところ、
悪影響のほうが目立ちました。区切りが減って長い文になる、半角の「, 」や「? 」が混ざる、
語に引きずられた怪しい文章が出る、「引き継ぎ」が落ちるなどです(良くなったのは「輪番表」など数語)。
語が多いと、プロンプトの文体まで真似されるようです。再開するときは、実際に誤認した固有名詞だけ、
10〜20 語ほどに絞って、再テストしてください。個人的な語が入るため、`hotwords.txt` は git に入れません(`.gitignore` 済み)。

## ディスクの空き

アップロードは、ホームのあるディスクの一時ファイルに書かれます。空きが `MIN_FREE_MB`(既定 300)MB を切ると、
`POST /v1/audio/transcriptions` は HTTP 507 で断り、アプリにその理由を返します
(これがないと、アプリには「400 error parsing the body」としか見えません)。`GET /v1/amuless` の `free_mb` でも、残りが分かります。
2026-12-16 に、Mac のディスクが満杯になり、一晩ぶんの文字起こしがすべて失敗しました。

## 制限

- 一度に 1 つの音声だけを処理します(上流が GPU 1 つのため)。
- 小さな声や、遠い声は、VAD で落ちることがあります。落ちすぎるときは、`VAD_THRESHOLD` を下げてください。
- このフォルダには、アドレスやトークンは入っていません。上流の URL は、環境変数で渡します。
