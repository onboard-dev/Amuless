import 'dart:async';

import 'package:flutter/material.dart';
import 'package:permission_handler/permission_handler.dart';

import 'button_test_page.dart';
import 'done_files_page.dart';
import 'event_log_page.dart';
import 'pending_files_page.dart';
import 'drain/drain_schedule.dart';

/// Whisper server, Memoria URL and API token. The token is stored encrypted on the native side.
class SettingsPage extends StatefulWidget {
  const SettingsPage({super.key});

  @override
  State<SettingsPage> createState() => _SettingsPageState();
}

class _SettingsPageState extends State<SettingsPage> {
  final _whisperUrl = TextEditingController();
  final _model = TextEditingController();
  final _whisperFallback = TextEditingController();
  final _memoriaUrl = TextEditingController();
  final _token = TextEditingController();
  bool _hasToken = false;
  String _notebookId = '';
  String _notebookTitle = '';
  bool _loadingNotebooks = false;
  int _pauseMin = 60;
  bool _loaded = false;
  bool _testing = false;
  List<String> _results = const [];
  DrainStatus? _drain;
  int _binCount = 0;
  Timer? _poll;

  @override
  void initState() {
    super.initState();
    _load();
    _refreshStatus();
    _poll = Timer.periodic(const Duration(seconds: 3), (_) => _refreshStatus());
  }

  Future<void> _refreshStatus() async {
    try {
      final st = await DrainSchedule.status();
      final bins = (await pendingBinFiles()).length;
      if (!mounted) return;
      setState(() {
        _drain = st;
        _binCount = bins;
      });
    } catch (_) {}
  }

  String _transcribeSummary(DrainStatus d) {
    String two(int v) => v.toString().padLeft(2, '0');
    final at = d.transcribeAt;
    final saved = at == null ? '未保存' : '${at.month}/${at.day} ${two(at.hour)}:${two(at.minute)}';
    final what = switch (d.transcribeResult) {
      'ok' => '',
      'no_speech' => '(話し声なし)',
      'cancelled' => '(待機を取り消しました)',
      'not_configured' => '(設定が未入力です)',
      'whisper_failed' => '(文字起こしに失敗。自動で再試行)',
      'memoria_failed' => '(memoria への保存に失敗)',
      'error' => '(エラー)',
      _ => '',
    };
    return [
      if (d.transcribing) '文字起こし中…',
      '最終保存 $saved$what',
      '待機中 ${d.pendingFiles} 件',
      'Tailscale ${d.tailscaleUp ? '接続中' : '切断中'}',
    ].join(' ・ ');
  }

  Future<void> _cancelPending(DrainStatus d) async {
    final ok = await showDialog<bool>(
      context: context,
      builder: (c) => AlertDialog(
        title: Text('待機中の ${d.pendingFiles} 件を取り消しますか?'),
        content: const Text('文字起こしは中止され、録音は「処理済みの録音」に戻ります(7 日間残ります)。文字起こしは、そこから選んで、やり直せます。'),
        actions: [
          TextButton(onPressed: () => Navigator.pop(c, false), child: const Text('やめる')),
          FilledButton(onPressed: () => Navigator.pop(c, true), child: const Text('取り消す')),
        ],
      ),
    );
    if (ok != true) return;
    await DrainSchedule.cancelPending();
    await _refreshStatus();
  }

  @override
  void dispose() {
    _poll?.cancel();
    _whisperUrl.dispose();
    _model.dispose();
    _whisperFallback.dispose();
    _memoriaUrl.dispose();
    _token.dispose();
    super.dispose();
  }

  Future<void> _load() async {
    final s = await DrainSchedule.getSettings();
    final st = await DrainSchedule.status();
    if (!mounted) return;
    _pauseMin = st.pauseReminderMin;
    setState(() {
      _whisperUrl.text = s.whisperUrl;
      _model.text = s.whisperModel;
      _whisperFallback.text = s.whisperFallbackUrl;
      _memoriaUrl.text = s.memoriaUrl;
      _hasToken = s.hasToken;
      _notebookId = s.notebookId;
      _notebookTitle = s.notebookTitle;
      _loaded = true;
    });
  }

  Future<void> _save() async {
    await DrainSchedule.saveSettings(
      whisperUrl: _whisperUrl.text,
      whisperModel: _model.text,
      whisperFallbackUrl: _whisperFallback.text,
      memoriaUrl: _memoriaUrl.text,
      token: _token.text.isEmpty ? null : _token.text,
    );
    _token.clear();
    await _load();
  }

  Future<void> _pickNotebook() async {
    setState(() => _loadingNotebooks = true);
    await _save(); // the list needs the URL and token that are on screen
    List<Notebook> items = const [];
    String? error;
    try {
      items = await DrainSchedule.listNotebooks();
    } catch (e) {
      error = '$e';
    }
    if (!mounted) return;
    setState(() => _loadingNotebooks = false);
    if (error != null) {
      ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(error)));
      return;
    }
    final chosen = await showDialog<Notebook>(
      context: context,
      builder: (ctx) => SimpleDialog(
        title: const Text('保存先のノートブック'),
        children: [
          if (items.isEmpty) const Padding(padding: EdgeInsets.all(24), child: Text('ノートブックがありません')),
          for (final n in items)
            ListTile(
              leading: Icon(n.id == _notebookId ? Icons.radio_button_checked : Icons.radio_button_unchecked),
              title: Text(n.title),
              onTap: () => Navigator.of(ctx).pop(n),
            ),
        ],
      ),
    );
    if (chosen == null) return;
    await DrainSchedule.saveSettings(notebookId: chosen.id, notebookTitle: chosen.title);
    await _load();
  }

  Future<void> _clearToken() async {
    await DrainSchedule.saveSettings(token: '');
    await _load();
  }

  Future<void> _test() async {
    setState(() {
      _testing = true;
      _results = const [];
    });
    await _save();
    final r = await DrainSchedule.testConnections();
    if (mounted) {
      setState(() {
        _testing = false;
        _results = r;
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('設定')),
      body: SafeArea(top: false, child: !_loaded
          ? const Center(child: CircularProgressIndicator())
          : ListView(padding: const EdgeInsets.all(16), children: [
              Row(children: [
                FilledButton(onPressed: _save, child: const Text('保存')),
                const SizedBox(width: 12),
                OutlinedButton(onPressed: _testing ? null : _test, child: Text(_testing ? 'テスト中…' : '保存して接続テスト')),
              ]),
              const SizedBox(height: 12),
              for (final r in _results) Padding(padding: const EdgeInsets.symmetric(vertical: 2), child: Text(r)),
              const SizedBox(height: 24),
              Text('文字起こしサーバー(Whisper)', style: Theme.of(context).textTheme.titleMedium),
              const SizedBox(height: 8),
              TextField(
                controller: _whisperUrl,
                keyboardType: TextInputType.url,
                decoration: const InputDecoration(
                  labelText: 'ベース URL',
                  hintText: 'http://<MacのTailscale IP>:8001/v1',
                  helperText: '8001 は VAD 中継サーバー(tools/vad_proxy)。直接つなぐなら mlx-audio の 8000',
                  border: OutlineInputBorder(),
                ),
              ),
              const SizedBox(height: 12),
              TextField(
                controller: _whisperFallback,
                keyboardType: TextInputType.url,
                decoration: const InputDecoration(
                  labelText: '予備の URL(任意)',
                  hintText: 'http://<MacのローカルIP>:8001/v1',
                  helperText: 'メインにつながらないとき、こちらを試します(家の Wi-Fi など)',
                  border: OutlineInputBorder(),
                ),
              ),
              const SizedBox(height: 12),
              TextField(
                controller: _model,
                decoration: const InputDecoration(labelText: 'モデル名', border: OutlineInputBorder()),
              ),
              const SizedBox(height: 24),
              Text('memoria', style: Theme.of(context).textTheme.titleMedium),
              const SizedBox(height: 8),
              TextField(
                controller: _memoriaUrl,
                keyboardType: TextInputType.url,
                decoration: const InputDecoration(
                  labelText: 'URL',
                  hintText: 'https://<ホスト>:8443',
                  border: OutlineInputBorder(),
                ),
              ),
              const SizedBox(height: 12),
              TextField(
                controller: _token,
                obscureText: true,
                autocorrect: false,
                enableSuggestions: false,
                decoration: InputDecoration(
                  labelText: 'API トークン(mmr_...)',
                  helperText: _hasToken ? '保存済み(空欄のままなら変更しません)' : '未保存',
                  border: const OutlineInputBorder(),
                  suffixIcon: _hasToken
                      ? IconButton(onPressed: _clearToken, icon: const Icon(Icons.delete_outline), tooltip: 'トークンを削除')
                      : null,
                ),
              ),
              const SizedBox(height: 12),
              Card(
                margin: EdgeInsets.zero,
                child: ListTile(
                  leading: const Icon(Icons.book_outlined),
                  title: const Text('保存先のノートブック'),
                  subtitle: Text(_notebookId.isEmpty ? '未選択(タップして選ぶ)' : '$_notebookTitle\nセクション「文字起こし」に保存します'),
                  isThreeLine: _notebookId.isNotEmpty,
                  trailing: _loadingNotebooks
                      ? const SizedBox(width: 24, height: 24, child: CircularProgressIndicator(strokeWidth: 2))
                      : const Icon(Icons.chevron_right),
                  onTap: _loadingNotebooks ? null : _pickNotebook,
                ),
              ),
              const SizedBox(height: 24),
              Text('文字起こしの状態', style: Theme.of(context).textTheme.titleMedium),
              const SizedBox(height: 8),
              if (_drain != null)
                Card(
                  margin: EdgeInsets.zero,
                  child: Padding(
                    padding: const EdgeInsets.all(12),
                    child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                      Text(_transcribeSummary(_drain!)),
                      if (_drain!.transcribeError.isNotEmpty)
                        Padding(
                          padding: const EdgeInsets.only(top: 4),
                          child: Text(_drain!.transcribeError, style: TextStyle(color: Theme.of(context).colorScheme.error)),
                        ),
                      if (_drain!.pendingFiles > 0)
                        Align(
                          alignment: Alignment.centerRight,
                          child: TextButton.icon(
                            icon: const Icon(Icons.cancel_outlined),
                            label: Text('待機中の ${_drain!.pendingFiles} 件を取り消す(処理済みに戻す)'),
                            onPressed: () => _cancelPending(_drain!),
                          ),
                        ),
                    ]),
                  ),
                ),
              const SizedBox(height: 12),
              Card(
                margin: EdgeInsets.zero,
                child: ListTile(
                  leading: const Icon(Icons.inbox_outlined),
                  title: Text('取り込み済みの録音 ($_binCount)'),
                  subtitle: const Text('文字起こしを待っている録音の一覧'),
                  trailing: const Icon(Icons.chevron_right),
                  onTap: () => Navigator.of(context).push(MaterialPageRoute(builder: (_) => const PendingFilesPage())),
                ),
              ),
              const SizedBox(height: 12),
              Card(
                margin: EdgeInsets.zero,
                child: ListTile(
                  leading: const Icon(Icons.battery_saver_outlined),
                  title: const Text('電池の最適化を除外'),
                  subtitle: const Text('バックグラウンドでも、録音の取り込みと接続が止まらないようにします'),
                  onTap: () => Permission.ignoreBatteryOptimizations.request(),
                ),
              ),
              const SizedBox(height: 24),
              Text('録音の停止', style: Theme.of(context).textTheme.titleMedium),
              const SizedBox(height: 8),
              DropdownButtonFormField<int>(
                initialValue: const [0, 5, 30, 60, 90, 120, 180].contains(_pauseMin) ? _pauseMin : 60,
                decoration: const InputDecoration(labelText: '録音が止まったままのとき通知する', border: OutlineInputBorder()),
                items: const [
                  DropdownMenuItem(value: 0, child: Text('通知しない')),
                  DropdownMenuItem(value: 5, child: Text('5分後(テスト用)')),
                  DropdownMenuItem(value: 30, child: Text('30分後')),
                  DropdownMenuItem(value: 60, child: Text('1時間後')),
                  DropdownMenuItem(value: 90, child: Text('1時間30分後')),
                  DropdownMenuItem(value: 120, child: Text('2時間後')),
                  DropdownMenuItem(value: 180, child: Text('3時間後')),
                ],
                onChanged: (v) async {
                  if (v == null) return;
                  await DrainSchedule.setPauseReminder(v);
                  setState(() => _pauseMin = v);
                },
              ),
              const SizedBox(height: 12),
              Card(
                margin: EdgeInsets.zero,
                child: ListTile(
                  leading: const Icon(Icons.touch_app_outlined),
                  title: const Text('ペンダントのボタンテスト'),
                  subtitle: const Text('ボタンを押したときに信号が届くか調べます'),
                  trailing: const Icon(Icons.chevron_right),
                  onTap: () => Navigator.of(context).push(MaterialPageRoute(builder: (_) => const ButtonTestPage())),
                ),
              ),
              const SizedBox(height: 12),
              Card(
                margin: EdgeInsets.zero,
                child: ListTile(
                  leading: const Icon(Icons.audio_file_outlined),
                  title: const Text('処理済みの録音'),
                  subtitle: const Text('文字起こし済みでスマホに残っている録音(7 日間)。やり直しもできます'),
                  trailing: const Icon(Icons.chevron_right),
                  onTap: () => Navigator.of(context).push(MaterialPageRoute(builder: (_) => const DoneFilesPage())),
                ),
              ),
              const SizedBox(height: 8),
              Card(
                margin: EdgeInsets.zero,
                child: ListTile(
                  leading: const Icon(Icons.history),
                  title: const Text('動作の記録'),
                  subtitle: const Text('接続・切断、サービスの終了、アプリが終了させられた理由など'),
                  trailing: const Icon(Icons.chevron_right),
                  onTap: () => Navigator.of(context).push(MaterialPageRoute(builder: (_) => const EventLogPage())),
                ),
              ),
              const SizedBox(height: 24),
              const Text(
                'スマホで Tailscale をオンにしておいてください。トークンはこの端末の暗号化領域にだけ保存され、画面やログには出ません。',
                style: TextStyle(fontSize: 12),
              ),
            ])),
    );
  }
}
