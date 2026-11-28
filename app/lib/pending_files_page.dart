import 'dart:io';

import 'package:flutter/material.dart';
import 'package:path_provider/path_provider.dart';

/// Recordings drained from the pendant that are still waiting for transcription (`.bin` files).
class PendingFilesPage extends StatefulWidget {
  const PendingFilesPage({super.key});

  @override
  State<PendingFilesPage> createState() => _PendingFilesPageState();
}

class _PendingFilesPageState extends State<PendingFilesPage> {
  List<FileSystemEntity>? _files;

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    final files = await pendingBinFiles();
    if (mounted) setState(() => _files = files);
  }

  @override
  Widget build(BuildContext context) {
    final files = _files;
    return Scaffold(
      appBar: AppBar(title: Text('取り込み済みの録音${files == null ? '' : ' (${files.length})'}'), actions: [
        IconButton(icon: const Icon(Icons.refresh), tooltip: '再読み込み', onPressed: _load),
      ]),
      body: SafeArea(top: false, child: files == null
          ? const Center(child: CircularProgressIndicator())
          : files.isEmpty
              ? const Center(child: Text('文字起こしを待っている録音はありません'))
              : ListView(children: [
                  for (final f in files)
                    ListTile(
                      dense: true,
                      title: Text(f.path.split(Platform.pathSeparator).last),
                      subtitle: Text('${(f.statSync().size / 1024).round()} KB'),
                    ),
                ])),
    );
  }
}

/// `.bin` recordings in the app directory, newest first.
Future<List<FileSystemEntity>> pendingBinFiles() async {
  final dir = await getApplicationDocumentsDirectory();
  return dir.listSync().where((e) => e.path.endsWith('.bin')).toList()..sort((a, b) => b.path.compareTo(a.path));
}
