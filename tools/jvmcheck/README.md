# tools/jvmcheck（開発用）

RawLab の画面以外のコード（`MainActivity.kt` と `Presets.kt` 以外）を、Android SDK なしで
コンパイルして数値テストするための一式です。アプリのビルド（Gradle）には含まれません。

- `stubs/` … `android.graphics.Bitmap` / `Matrix`、`org.json`、`kotlinx.coroutines.CancellationException`、
  `android.hardware.camera2`（v0.19.2、型だけ。LensInfoProbe のコンパイル確認用）
  の最小スタブ。Bitmap は int 配列で実際に動くので、8bit 処理もそのまま実行できます
  （回転は Android と同じ行列計算、縮小は簡易バイリニア）。
- `tests/Scene.kt` … 合成DNG（10bit、RGGB/GBRG、ノイズ・白飛び・色票・グレーランプ入り）と、
  全処理を通るパラメータの組。
- `tests/Regression8.kt` … 8bit 各段のハッシュを出力。新旧コミットで実行して diff すれば、
  8bit 処理が変わっていないかを確認できます。
- `tests/Check16.kt` … 16bit 経路の検証：8bit 経路との一致、向き8種、バンディング、
  面積平均縮小、PNG 書き出し、1200万画素の所要時間。
- `tests/AutoCheck.kt` … 自動補正（v0.19）の検証：露出不足/過多・夜景・逆光・雪・霞・電球色/日陰の
  色かぶり・芝生・一面の緑の合成シーンで、明るさ・被写体の持ち上げ・色かぶり除去などが
  狙いどおりかを確認。実写真での失敗例が手に入ったら、ここにシーンとして追加していく。

実行：リポジトリのルートで `tools/jvmcheck/run.sh`（`regression` を付けるとハッシュも出力）。
kotlinc 1.9.24 は npm の `kotlin-compiler@1.9.24` に完全な配布物が入っています。
書き出された `build/test16.png` は Python の pypng などで画素一致を確認できます。

注意：スタブは本物の Android ではありません。Bitmap.createScaledBitmap の補間などは実機と
細部が違うため、ここでの合格はビルドと実機確認の代わりにはなりません。
