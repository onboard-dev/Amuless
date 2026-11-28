import 'package:flutter/material.dart';

import 'drain/drain_schedule.dart';

/// Recordings that were already transcribed but are still on the phone (kept 7 days).
/// For "I did record it, but the note doesn't have it": pick them and transcribe again.
class DoneFilesPage extends StatefulWidget {
  const DoneFilesPage({super.key});

  @override
  State<DoneFilesPage> createState() => _DoneFilesPageState();
}

class _DoneFilesPageState extends State<DoneFilesPage> {
  List<DoneRecording>? _files;
  final _selected = <String>{};

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    final f = await DrainSchedule.doneFiles();
    if (mounted) setState(() => _files = f);
  }

  static String _two(int n) => n.toString().padLeft(2, '0');
  static String _time(DateTime d) => '${_two(d.hour)}:${_two(d.minute)}:${_two(d.second)}';
  /// Recording day as the notes count it: 04:00-04:00, so 00:30 belongs to the evening before.
  static String _day(DateTime t) {
    final d = t.subtract(const Duration(hours: 4));
    return '${d.year}-${_two(d.month)}-${_two(d.day)}';
  }

  static String _length(Duration d) {
    if (d.inMinutes >= 1) return '約 ${d.inMinutes} 分';
    return '約 ${d.inSeconds} 秒';
  }

  Future<void> _transcribeAgain() async {
    var replace = false;
    final ok = await showDialog<bool>(
      context: context,
      builder: (c) => StatefulBuilder(
        builder: (c, setLocal) => AlertDialog(
          title: Text('${_selected.length} 件を文字起こしし直しますか?'),
          content: Column(mainAxisSize: MainAxisSize.min, crossAxisAlignment: CrossAxisAlignment.start, children: [
            const Text('選んだ録音をまとめて文字起こしし、日ごと(午前 4 時区切り)のノートに書き込みます。複数の日を選んでも、日ごとに別のノートになります。'),
            const SizedBox(height: 8),
            CheckboxListTile(
              contentPadding: EdgeInsets.zero,
              controlAffinity: ListTileControlAffinity.leading,
              value: replace,
              onChanged: (v) => setLocal(() => replace = v == true),
              title: const Text('ノートの本文を置き換える'),
              subtitle: Text(replace
                  ? 'その日のノートの本文は消えて、選んだ録音の文字だけになります。その日の録音を、すべて選んでください(日付の見出しの「この日をすべて選ぶ」が便利です)。'
                  : 'ノートの末尾に追記します。すでにノートにある時間帯を選ぶと、同じ内容が重複して入ります。'),
            ),
          ]),
          actions: [
            TextButton(onPressed: () => Navigator.pop(c, false), child: const Text('やめる')),
            FilledButton(onPressed: () => Navigator.pop(c, true), child: const Text('文字起こしする')),
          ],
        ),
      ),
    );
    if (ok != true) return;
    final n = await DrainSchedule.requeueDone(_selected.toList(), replace: replace);
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(SnackBar(
      content: Text(n < 0
          ? '文字起こしの実行中か、待機中の録音があります。終わってからやり直してください'
          : '$n 件を待機に戻しました。文字起こしを始めます'),
    ));
    if (n >= 0) _selected.clear();
    await _load();
  }

  Future<void> _exportWav() async {
    final messenger = ScaffoldMessenger.of(context);
    messenger.showSnackBar(const SnackBar(content: Text('WAV を書き出しています…')));
    final paths = await DrainSchedule.exportWav(_selected.toList());
    messenger.hideCurrentSnackBar();
    if (!mounted) return;
    await showDialog<void>(
      context: context,
      builder: (c) => AlertDialog(
        title: Text('${paths.length} 件を書き出しました'),
        content: SelectableText(
          paths.isEmpty
              ? '書き出せたファイルがありません'
              : '${paths.first.substring(0, paths.first.lastIndexOf('/'))}\n\n'
                  'PC から: adb pull <上のフォルダ> で取り出せます(他の Whisper の設定を、同じ音声で試すための機能です)。',
        ),
        actions: [TextButton(onPressed: () => Navigator.pop(c), child: const Text('OK'))],
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final files = _files;
    return Scaffold(
      appBar: AppBar(title: const Text('処理済みの録音'), actions: [
        IconButton(onPressed: _load, icon: const Icon(Icons.refresh), tooltip: '更新'),
      ]),
      floatingActionButton: _selected.isEmpty
          ? null
          : Column(mainAxisSize: MainAxisSize.min, crossAxisAlignment: CrossAxisAlignment.end, children: [
              FloatingActionButton.extended(
                heroTag: 'wav',
                onPressed: _exportWav,
                icon: const Icon(Icons.file_download_outlined),
                label: Text('${_selected.length} 件を WAV で書き出す'),
              ),
              const SizedBox(height: 8),
              FloatingActionButton.extended(
                heroTag: 'redo',
                onPressed: _transcribeAgain,
                icon: const Icon(Icons.replay),
                label: Text('${_selected.length} 件を文字起こしし直す'),
              ),
            ]),
      body: SafeArea(top: false, child: files == null
          ? const Center(child: CircularProgressIndicator())
          : files.isEmpty
              ? const Center(child: Text('処理済みの録音はありません'))
              : ListView(
                  padding: const EdgeInsets.only(bottom: 88),
                  children: [
                    const Padding(
                      padding: EdgeInsets.all(12),
                      child: Text('文字起こしが終わった録音は、7 日間スマホに残ります。長さは、データの大きさからの目安です。', style: TextStyle(fontSize: 12.5)),
                    ),
                    for (var i = 0; i < files.length; i++) ...[
                      if (i == 0 || _day(files[i].start) != _day(files[i - 1].start))
                        Padding(
                          padding: const EdgeInsets.fromLTRB(12, 12, 12, 4),
                          child: Row(children: [
                            Expanded(child: Text(_day(files[i].start), style: const TextStyle(fontWeight: FontWeight.bold))),
                            TextButton(
                              onPressed: () => setState(() {
                                final day = _day(files[i].start);
                                final names = files.where((f) => _day(f.start) == day).map((f) => f.name);
                                if (names.every(_selected.contains)) {
                                  _selected.removeAll(names);
                                } else {
                                  _selected.addAll(names);
                                }
                              }),
                              child: const Text('この日をすべて選ぶ'),
                            ),
                          ]),
                        ),
                      CheckboxListTile(
                        dense: true,
                        value: _selected.contains(files[i].name),
                        onChanged: (v) => setState(() => v == true ? _selected.add(files[i].name) : _selected.remove(files[i].name)),
                        title: Text('${_time(files[i].start)} 〜 ${_time(files[i].start.add(files[i].approxLength))}'),
                        subtitle: Text('${_length(files[i].approxLength)} · ${(files[i].size / 1024).round()} KB'),
                      ),
                    ],
                  ],
                )),
    );
  }
}
