import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:permission_handler/permission_handler.dart';

import 'ble/pendant_ble.dart';
import 'drain/drain_schedule.dart';
import 'notes_page.dart';
import 'settings_page.dart';

// Flat milky palette (no gradients, no shadows).
const _sheetBg = Color(0xFFF2F7FC);
const _blue = Color(0xFF7FB2E5);
const _chipBlue = Color(0xFFDCECF8);
const _salmon = Color(0xFFF6D9D4);
const _okBg = Color(0xFFD6EBDD);
const _okText = Color(0xFF2E7D4F);
const _greyBg = Color(0xFFE4E8ED);
const _ink = Color(0xFF1F2D3D);
const _inkSoft = Color(0xFF6B7785);
const _warnYellow = Color(0xFFE6B84C);
const _warnRed = Color(0xFFD9534F);

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(const AmulessApp());
}

class AmulessApp extends StatelessWidget {
  const AmulessApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'Amuless',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        colorScheme: ColorScheme.fromSeed(seedColor: _blue, surface: _sheetBg),
        scaffoldBackgroundColor: _sheetBg,
        useMaterial3: true,
      ),
      home: const HomeShell(),
    );
  }
}

/// The activity window is transparent. This shell only opens the bottom sheet and finishes the
/// activity when the sheet is closed (outside tap, swipe down, back).
class HomeShell extends StatefulWidget {
  const HomeShell({super.key});

  @override
  State<HomeShell> createState() => _HomeShellState();
}

class _HomeShellState extends State<HomeShell> {
  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addPostFrameCallback((_) => _open());
  }

  Future<void> _open() async {
    if (!mounted) return;
    await showModalBottomSheet<void>(
      context: context,
      isScrollControlled: true,
      useSafeArea: true,
      showDragHandle: true,
      backgroundColor: _sheetBg,
      shape: const RoundedRectangleBorder(borderRadius: BorderRadius.vertical(top: Radius.circular(24))),
      // Content height up to 80% of the screen; beyond that the sheet scrolls inside. The limit is
      // read inside the builder: the first frame can still report a 0x0 window.
      builder: (sheetContext) => ConstrainedBox(
        constraints: BoxConstraints(maxHeight: MediaQuery.sizeOf(sheetContext).height * 0.8),
        child: const HomePage(),
      ),
    );
    SystemNavigator.pop();
  }

  @override
  Widget build(BuildContext context) => const Scaffold(backgroundColor: Colors.transparent);
}

class HomePage extends StatefulWidget {
  const HomePage({super.key});

  @override
  State<HomePage> createState() => _HomePageState();
}

class _HomePageState extends State<HomePage> {
  final ble = PendantBle.instance;
  DrainStatus? drain;
  Timer? _poll;
  Timer? _noticeTimer;
  String? _notice;
  int? _lastPages;
  DateTime? _pagesChangedAt;
  DateTime? _pagesCheckedAt;

  @override
  void initState() {
    super.initState();
    ble.addListener(_refresh);
    Permission.notification.request(); // for the "recording is paused" reminder
    _start();
    _pollStatus();
    _poll = Timer.periodic(const Duration(seconds: 3), (_) => _pollStatus());
  }

  @override
  void dispose() {
    _poll?.cancel();
    _noticeTimer?.cancel();
    ble.removeListener(_refresh);
    super.dispose();
  }

  Future<void> _start() async {
    await [Permission.bluetoothScan, Permission.bluetoothConnect, Permission.locationWhenInUse, Permission.notification]
        .request();
    await ble.init();
  }

  Future<void> _pollStatus() async {
    try {
      final st = await DrainSchedule.status();
      if (mounted) {
        setState(() {
          drain = st;
          final n = _unfetched(st);
          if (n != null) {
            _pagesCheckedAt = DateTime.now();
            if (n != _lastPages) _pagesChangedAt = DateTime.now();
            _lastPages = n;
          }
        });
      }
    } catch (_) {}
  }

  Future<void> _pickTime() async {
    final d = drain;
    final picked = await showTimePicker(
      context: context,
      initialTime: TimeOfDay(hour: d?.hour ?? 2, minute: d?.minute ?? 0),
      helpText: '毎日、音声を取り込む時刻',
    );
    if (picked == null) return;
    await DrainSchedule.setTime(picked.hour, picked.minute);
    await _pollStatus();
  }

  Future<void> _drainNow() async {
    final started = await DrainSchedule.drainNow();
    if (!mounted) return;
    setState(() => _notice = started ? '取り込みを開始します' : 'ペンダントに接続したら取り込みます');
    _noticeTimer?.cancel();
    _noticeTimer = Timer(const Duration(seconds: 5), () {
      if (mounted) setState(() => _notice = null);
    });
    await _pollStatus();
  }

  void _refresh() {
    if (mounted) setState(() {});
  }

  /// Pages still on the pendant: flash used (capacity minus free), which the periodic report keeps
  /// current. The page range in the report is a running page number (it exceeds the capacity), and the
  /// count read at drain start goes stale, so that one is only the fallback.
  int? _unfetched(DrainStatus st) {
    final t = st.totalPages, f = st.freePages;
    if (t != null && f != null && t > 0 && f >= 0 && f <= t) return t - f;
    return st.pagesStored;
  }

  // ── formatting ──

  String _two(int v) => v.toString().padLeft(2, '0');
  String _hm(DateTime t) => '${_two(t.hour)}:${_two(t.minute)}:${_two(t.second)}';
  String _hm5(DateTime t) => '${_two(t.hour)}:${_two(t.minute)}';
  String _n(int v) => v.toString().replaceAllMapped(RegExp(r'\B(?=(\d{3})+(?!\d))'), (_) => ',');

  // ── pieces ──

  Widget _chip(String text, Color bg, {Color fg = _ink, bool bold = true}) => Container(
        height: 32,
        padding: const EdgeInsets.symmetric(horizontal: 12),
        decoration: BoxDecoration(color: bg, borderRadius: BorderRadius.circular(16)),
        // widthFactor: 1 keeps the chip as wide as its text (a Container with `alignment` would fill the row).
        child: Center(
          widthFactor: 1,
          child: Text(
            text,
            style: TextStyle(fontSize: 13, color: fg, fontWeight: bold ? FontWeight.w700 : FontWeight.w500),
          ),
        ),
      );

  Widget _card(Widget child) => Container(
        width: double.infinity,
        padding: const EdgeInsets.all(12),
        decoration: BoxDecoration(color: Colors.white, borderRadius: BorderRadius.circular(16)),
        child: child,
      );

  /// A button that is only as big as its label.
  Widget _smallButton(String label, VoidCallback? onPressed) => FilledButton.tonal(
        onPressed: onPressed,
        style: FilledButton.styleFrom(
          backgroundColor: _chipBlue,
          foregroundColor: _ink,
          minimumSize: Size.zero,
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 6),
          tapTargetSize: MaterialTapTargetSize.shrinkWrap,
          visualDensity: VisualDensity.compact,
          textStyle: const TextStyle(fontSize: 13, fontWeight: FontWeight.w600),
        ),
        child: Text(label),
      );

  /// Recording state. A recording pendant reports storage every few seconds; silence for 2 minutes
  /// while connected means it was paused with a long press.
  Widget _recordingChip() {
    final s = drain?.signalAt;
    if (!ble.ready || s == null) return _chip('● 未接続', _greyBg, fg: _inkSoft);
    final quiet = DateTime.now().difference(s);
    if (quiet.inSeconds <= 120) return _chip('● 録音中', _okBg, fg: _okText);
    return _chip('● 録音停止中 ${quiet.inMinutes}分', _salmon, fg: const Color(0xFF7A3B32));
  }

  Widget _statusChips() {
    final d = drain;
    final btOk = ble.ready;
    final vpnOk = d?.tailscaleUp ?? false;
    final link = btOk && vpnOk
        ? _chip('BT・VPN 接続中', _chipBlue)
        : _chip(
            !btOk && !vpnOk ? 'BT・VPN 未接続' : (!btOk ? 'BT 未接続' : 'VPN 未接続'),
            _greyBg,
            fg: _inkSoft,
          );
    return Wrap(spacing: 6, runSpacing: 6, children: [
      _recordingChip(),
      if ((d?.battery ?? -1) >= 0) _chip('電池 ${d!.battery}%', _chipBlue),
      link,
    ]);
  }

  Widget _header() => Row(children: [
        ClipRRect(
          borderRadius: BorderRadius.circular(7),
          child: Image.asset('assets/amuless_icon.png', width: 28, height: 28),
        ),
        const SizedBox(width: 8),
        Text(
          'Amuless',
          style: Theme.of(context).textTheme.titleLarge?.copyWith(fontWeight: FontWeight.w800, color: _ink),
        ),
        const Spacer(),
        IconButton(
          icon: const Icon(Icons.history),
          tooltip: '保存したノート',
          onPressed: () => Navigator.of(context).push(MaterialPageRoute(builder: (_) => const NotesPage())),
        ),
        IconButton(
          icon: const Icon(Icons.settings_outlined),
          tooltip: '設定',
          onPressed: () => Navigator.of(context).push(MaterialPageRoute(builder: (_) => const SettingsPage())),
        ),
      ]);

  Widget _pendantCard() {
    final d = drain;
    final used = d?.storageUsed;
    final at = d?.signalAt ?? d?.batteryAt;
    final bar = used == null
        ? Colors.transparent
        : used > 0.9
            ? _warnRed
            : used > 0.7
                ? _warnYellow
                : _blue;
    return _card(Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
      Row(crossAxisAlignment: CrossAxisAlignment.center, children: [
        Text('Pendant', style: Theme.of(context).textTheme.titleMedium?.copyWith(fontWeight: FontWeight.w800, color: _ink)),
        const SizedBox(width: 12),
        // Expanded takes all the room left of the button. (Flexible + Spacer split it 50/50, which wrapped the text.)
        Expanded(
          child: (d != null && !d.draining && _unfetched(d) != null)
              ? Text(
                  '未取得 ${_n(_unfetched(d)!)} ページ',
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: const TextStyle(fontSize: 13, color: _inkSoft),
                )
              : const SizedBox.shrink(),
        ),
        _smallButton('解除', ble.forget),
      ]),
      const SizedBox(height: 8),
      if (used == null)
        const Text('ストレージ使用量: 取得待ち', style: TextStyle(fontSize: 13, color: _inkSoft))
      else
        Row(children: [
          Expanded(
            child: ClipRRect(
              borderRadius: BorderRadius.circular(4),
              child: LinearProgressIndicator(
                value: used,
                minHeight: 8,
                color: bar,
                backgroundColor: const Color(0xFFE6EEF6),
              ),
            ),
          ),
          const SizedBox(width: 10),
          Text(
            '${(used * 100).round()}%${at == null ? '' : '(${_hm5(at)}時点)'}',
            style: const TextStyle(fontSize: 13, color: _inkSoft),
          ),
        ]),
    ]));
  }

  Widget _resultChip(DrainStatus d) {
    final last = d.lastDoneAt;
    if (last == null) return const SizedBox.shrink();
    return switch (d.lastResult) {
      'ok' => _chip('成功', _okBg, fg: _okText),
      'nothing_to_drain' => _chip('音声なし', _chipBlue),
      '' => const SizedBox.shrink(),
      final r => _chip('失敗($r)', _salmon, fg: const Color(0xFF7A3B32)),
    };
  }

  Widget _drainCard() {
    final d = drain;
    if (d == null) return const SizedBox.shrink();
    final last = d.lastDoneAt;
    final lastText = last == null ? 'まだ取り込んでいません' : '前回 ${last.month}/${last.day} ${_hm5(last)}';
    final added = (!d.draining && _unfetched(d) != null && _pagesChangedAt != null)
        ? '最終追加 ${_hm(_pagesChangedAt!)}(確認 ${_hm5(_pagesCheckedAt!)})'
        : null;
    return _card(Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
      Row(crossAxisAlignment: CrossAxisAlignment.center, children: [
        Text('取り込み', style: Theme.of(context).textTheme.titleMedium?.copyWith(fontWeight: FontWeight.w800, color: _ink)),
        const SizedBox(width: 8),
        Text('毎日 ${d.timeLabel}', style: const TextStyle(fontSize: 12, color: _inkSoft)),
        const Spacer(),
        _smallButton('時刻を変更', _pickTime),
      ]),
      const SizedBox(height: 8),
      Wrap(
        alignment: WrapAlignment.spaceBetween,
        crossAxisAlignment: WrapCrossAlignment.center,
        spacing: 12,
        runSpacing: 6,
        children: [
          Row(mainAxisSize: MainAxisSize.min, children: [
            Text(lastText, style: const TextStyle(fontSize: 13, color: _ink)),
            if (last != null) ...[const SizedBox(width: 6), _resultChip(d)],
          ]),
          if (added != null) Text(added, style: const TextStyle(fontSize: 13, color: _inkSoft)),
        ],
      ),
      if (d.draining) ...[
        const SizedBox(height: 8),
        Text(
          d.progressTotal == 0
              ? '取り込み準備中…'
              : '取り込み中 ${_n(d.progressDone)}/${_n(d.progressTotal)} ページ'
                  '(${(d.progressDone * 100 / d.progressTotal).clamp(0, 100).toStringAsFixed(0)}%)',
          style: const TextStyle(fontSize: 13, color: _inkSoft),
        ),
        const SizedBox(height: 6),
        ClipRRect(
          borderRadius: BorderRadius.circular(4),
          child: LinearProgressIndicator(
            value: d.progressTotal > 0 ? d.progressDone / d.progressTotal : null,
            minHeight: 8,
            color: _blue,
            backgroundColor: const Color(0xFFE6EEF6),
          ),
        ),
      ],
      const SizedBox(height: 10),
      Row(children: [
        FilledButton.icon(
          onPressed: d.draining ? null : _drainNow,
          icon: const Icon(Icons.download, size: 16),
          label: Text(d.draining ? '取り込み中…' : '今すぐ取り込む'),
          style: FilledButton.styleFrom(
            backgroundColor: _blue,
            foregroundColor: Colors.white,
            shape: const StadiumBorder(),
            minimumSize: Size.zero,
            padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 6),
            tapTargetSize: MaterialTapTargetSize.shrinkWrap,
            visualDensity: VisualDensity.compact,
            textStyle: const TextStyle(fontSize: 13, fontWeight: FontWeight.w700),
          ),
        ),
        if (_notice != null) ...[
          const SizedBox(width: 10),
          Flexible(child: Text(_notice!, style: const TextStyle(fontSize: 12, color: _inkSoft))),
        ],
      ]),
    ]));
  }

  Widget _transcribeCard() {
    final d = drain;
    if (d == null) return const SizedBox.shrink();
    return _card(Row(crossAxisAlignment: CrossAxisAlignment.center, children: [
      Text('文字起こし → memoria',
          style: Theme.of(context).textTheme.titleMedium?.copyWith(fontWeight: FontWeight.w800, color: _ink)),
      const SizedBox(width: 8),
      Expanded(
        child: d.transcribing
            ? const Text('実行中…', maxLines: 1, style: TextStyle(fontSize: 12, color: _inkSoft))
            : const SizedBox.shrink(),
      ),
      _smallButton(
        '今すぐ',
        d.transcribing
            ? null
            : () async {
                await DrainSchedule.transcribeNow();
                await _pollStatus();
              },
      ),
    ]));
  }

  Widget _pairCard() => _card(Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
        Text('ペンダントが未設定です',
            style: Theme.of(context).textTheme.titleMedium?.copyWith(fontWeight: FontWeight.w800, color: _ink)),
        const SizedBox(height: 8),
        FilledButton.icon(
          onPressed: ble.scanning ? ble.stopScan : ble.startScan,
          icon: const Icon(Icons.search),
          label: Text(ble.scanning ? 'スキャン停止' : 'ペンダントを探す'),
          style: FilledButton.styleFrom(backgroundColor: _blue, foregroundColor: Colors.white),
        ),
        for (final p in ble.found.values)
          ListTile(
            contentPadding: EdgeInsets.zero,
            title: Text(p.name.isEmpty ? '(no name)' : p.name),
            subtitle: Text('${p.uuid}  RSSI ${p.rssi}'),
            onTap: () => ble.pair(p),
          ),
      ]));

  @override
  Widget build(BuildContext context) {
    final paired = ble.pendantId != null;
    return SafeArea(
      top: false,
      child: SingleChildScrollView(
        padding: const EdgeInsets.fromLTRB(16, 0, 16, 16),
        child: Column(mainAxisSize: MainAxisSize.min, crossAxisAlignment: CrossAxisAlignment.stretch, children: [
          _header(),
          const SizedBox(height: 8),
          _statusChips(),
          const SizedBox(height: 8),
          if (paired) ...[
            _pendantCard(),
            const SizedBox(height: 8),
            _drainCard(),
            const SizedBox(height: 8),
            _transcribeCard(),
          ] else
            _pairCard(),
          if (ble.lastError != null) ...[
            const SizedBox(height: 8),
            Text(ble.lastError!, style: TextStyle(color: Theme.of(context).colorScheme.error)),
          ],
        ]),
      ),
    );
  }
}
