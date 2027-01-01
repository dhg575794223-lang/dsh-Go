import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../l10n/l10n.dart';
import '../../runtime/runtime_state.dart';
import '../common/app_dialog.dart';
import '../common/brief_notice.dart';
import '../settings/settings_widgets.dart';

/// Lets the person choose how long an idle local engine stays up after the
/// app goes to the background. 0 means it never stops automatically.
class EngineIdleStopSettings extends ConsumerStatefulWidget {
  const EngineIdleStopSettings({super.key});

  static const maxSeconds = 86400;

  @override
  ConsumerState<EngineIdleStopSettings> createState() => _EngineIdleStopSettingsState();
}

class _EngineIdleStopSettingsState extends ConsumerState<EngineIdleStopSettings> {
  int? _seconds;
  bool _saving = false;

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    try {
      final seconds = await ref.read(runtimeBridgeProvider).idleStopSeconds();
      if (!mounted) return;
      setState(() => _seconds = seconds);
    } catch (_) {
      // Older native side: leave the row disabled.
    }
  }

  Future<void> _edit(int current) async {
    final chosen = await showAppDialog<int>(
      context: context,
      builder: (context) => _EngineIdleStopDialog(initial: current),
    );
    if (chosen == null || !mounted) return;
    setState(() => _saving = true);
    try {
      await ref.read(runtimeBridgeProvider).setIdleStopSeconds(chosen);
      if (!mounted) return;
      setState(() {
        _seconds = chosen;
        _saving = false;
      });
      showBriefNotice(context, context.l10n.commonSaved);
    } catch (_) {
      if (!mounted) return;
      setState(() => _saving = false);
      showBriefNotice(context, context.l10n.commonSaveFailedRetry);
    }
  }

  @override
  Widget build(BuildContext context) {
    final l10n = context.l10n;
    final seconds = _seconds;
    return SettingsTile(
      title: l10n.hubEngineIdleStop,
      subtitle: l10n.hubEngineIdleStopHint,
      value: seconds == null
          ? null
          : Text(
              seconds == 0 ? l10n.hubEngineIdleStopNever : l10n.engineFieldSeconds('$seconds'),
            ),
      onTap: seconds == null || _saving ? null : () => _edit(seconds),
    );
  }
}

class _EngineIdleStopDialog extends StatefulWidget {
  const _EngineIdleStopDialog({required this.initial});

  final int initial;

  @override
  State<_EngineIdleStopDialog> createState() => _EngineIdleStopDialogState();
}

class _EngineIdleStopDialogState extends State<_EngineIdleStopDialog> {
  late final TextEditingController _controller = TextEditingController(text: '${widget.initial}');
  String? _error;

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  void _submit() {
    final seconds = int.tryParse(_controller.text.trim());
    if (seconds == null || seconds < 0 || seconds > EngineIdleStopSettings.maxSeconds) {
      setState(() => _error = context.l10n.hubEngineIdleStopInvalid);
      return;
    }
    Navigator.of(context).pop(seconds);
  }

  @override
  Widget build(BuildContext context) {
    final l10n = context.l10n;
    return AlertDialog(
      title: Text(l10n.hubEngineIdleStop),
      content: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          TextField(
            controller: _controller,
            autofocus: true,
            keyboardType: TextInputType.number,
            inputFormatters: [FilteringTextInputFormatter.digitsOnly],
            onChanged: (_) {
              if (_error != null) setState(() => _error = null);
            },
            decoration: InputDecoration(
              suffixText: l10n.engineFieldSecondsUnit,
              errorText: _error,
            ),
            onSubmitted: (_) => _submit(),
          ),
          const SizedBox(height: 8),
          Text(l10n.hubEngineIdleStopDialogHint, style: Theme.of(context).textTheme.bodySmall),
        ],
      ),
      actions: [
        TextButton(onPressed: () => Navigator.of(context).pop(), child: Text(l10n.commonCancel)),
        FilledButton(onPressed: _submit, child: Text(l10n.commonSave)),
      ],
    );
  }
}