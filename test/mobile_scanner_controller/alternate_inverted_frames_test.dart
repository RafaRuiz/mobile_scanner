// Explicit local types, as the fork's own code does.
// ignore_for_file: omit_local_variable_types

import 'package:flutter_test/flutter_test.dart';
import 'package:mobile_scanner/src/enums/barcode_format.dart';
import 'package:mobile_scanner/src/mobile_scanner_controller.dart';
import 'package:mobile_scanner/src/mobile_scanner_platform_interface.dart';
import 'package:mobile_scanner/src/objects/barcode_capture.dart';

/// Records what [analyzeImage] is called with.
class _AnalyzeImageRecorder extends MobileScannerPlatform {
  String? path;
  List<BarcodeFormat>? formats;
  bool? tryInverted;

  @override
  Future<BarcodeCapture?> analyzeImage(
    String path, {
    List<BarcodeFormat> formats = const <BarcodeFormat>[],
    bool tryInverted = false,
  }) async {
    this.path = path;
    this.formats = formats;
    this.tryInverted = tryInverted;
    return null;
  }
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  group('alternateInvertedFrames (fork)', () {
    test('is on by default, and invertImage stays off', () {
      final MobileScannerController controller = MobileScannerController(
        autoStart: false,
      );

      expect(controller.alternateInvertedFrames, isTrue);
      expect(controller.invertImage, isFalse);
    });

    test('analyzeImage tries the image inverted by default', () async {
      final _AnalyzeImageRecorder platform = _AnalyzeImageRecorder();
      MobileScannerPlatform.instance = platform;
      final MobileScannerController controller = MobileScannerController(
        autoStart: false,
      );

      await controller.analyzeImage(
        '/tmp/code.png',
        formats: const <BarcodeFormat>[BarcodeFormat.dataMatrix],
      );

      expect(platform.path, '/tmp/code.png');
      expect(platform.formats, const <BarcodeFormat>[BarcodeFormat.dataMatrix]);
      expect(platform.tryInverted, isTrue);
    });

    test('analyzeImage does not try inverted when turned off', () async {
      final _AnalyzeImageRecorder platform = _AnalyzeImageRecorder();
      MobileScannerPlatform.instance = platform;
      final MobileScannerController controller = MobileScannerController(
        autoStart: false,
        alternateInvertedFrames: false,
      );

      await controller.analyzeImage('/tmp/code.png');

      expect(platform.tryInverted, isFalse);
    });

    test('analyzeImage keeps upstream behaviour with invertImage', () async {
      final _AnalyzeImageRecorder platform = _AnalyzeImageRecorder();
      MobileScannerPlatform.instance = platform;
      final MobileScannerController controller = MobileScannerController(
        autoStart: false,
        invertImage: true,
      );

      await controller.analyzeImage('/tmp/code.png');

      expect(platform.tryInverted, isFalse);
    });
  });
}
