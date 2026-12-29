/*
 * SimpMusic - https://github.com/maxrave-dev/SimpMusic
 * Copyright (C) 2023-present maxrave-dev and contributors
 *
 * Licensed under the GNU General Public License v3.0 with additional terms
 * under section 7 (see the LICENSE file). In short:
 * - Do not use this code in closed-source or non-GPL software. Any software
 *   that includes it and is distributed must be released, with its full
 *   source code, under the GPL v3.
 * - Keep this notice intact and show "Based on SimpMusic by maxrave-dev"
 *   in the app's About or Credits screen.
 * - Give modified versions a different name, application ID and icon, and do
 *   not use the SimpMusic name or logo.
 * - Do not use this code to train, fine-tune or evaluate AI models.
 *
 * Violations will be reported, including DMCA takedown notices to the
 * hosting service or app store.
 */

import SwiftUI
import WebKit
import ComposeApp
import OnnxRuntimeBindings
// Sentry 9.35.0 is built in Swift 5 mode and declares `SentrySDK.metrics` as a plain `public static var`,
// which Swift 6 rejects as shared mutable state; its metrics API is documented as thread-safe.
@preconcurrency import Sentry

final class AppDelegate: NSObject, UIApplicationDelegate {
    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        GoogleCastBridge.setUp()
        IosAppHooksKt.iosSetVocalModelTest(test: HtDemucsTest())
        IosAppHooksKt.iosSetMetricsBridge(bridge: SentryMetricsBridge())
        IosAppHooksKt.iosSetWebViewLinkBridge(bridge: InAppWebViewLinkBridge())
        return true
    }

    func application(_ application: UIApplication,
                     handleEventsForBackgroundURLSession identifier: String,
                     completionHandler: @escaping () -> Void) {
        // Kotlin keeps it and calls it once its background session has delivered every event, on the main
        // queue (IosDownloads.kt: BackgroundDownloadSession), where UIKit expects it.
        nonisolated(unsafe) let completion = completionHandler
        IosAppHooksKt.iosHandleBackgroundSessionEvents(identifier: identifier, completion: { completion() })
    }
}

/// Usage statistics through Sentry's metrics API, which is Swift-only. Telemetry.kt (common code) decides
/// what is sent and when; Sentry itself is started from Kotlin (MainViewController.kt) before any event goes out.
/// Nonisolated: Telemetry calls it from background threads (flush() blocks off the main thread).
nonisolated final class SentryMetricsBridge: NSObject, MetricsBridge {
    func count(name: String, attributes: [String: String]) {
        SentrySDK.metrics.count(name, value: 1, options: SentryMetricOptions(attributes: attributes))
    }

    func add(name: String, value: Double, attributes: [String: String]) {
        SentrySDK.metrics.distribution(name, value: value, options: SentryMetricOptions(attributes: attributes))
    }

    func flush() {
        SentrySDK.flush(timeout: 2)
    }

    /// Sampled on its own context: Sentry KMP cannot set the tracesSampler Android and Desktop use, and tracing
    /// stays off for everything else, as there.
    func appOpen() {
        let context = TransactionContext(name: "app.open", operation: "app.open", sampled: .yes,
                                         sampleRate: NSNumber(value: 1.0), sampleRand: nil)
        SentrySDK.startTransaction(transactionContext: context).finish()
    }
}

/// Wraps the navigation delegate of the in-app login WebViews (Cookies.ios.kt), see WebViewLinkBridge in
/// IosAppHooks.kt: Kotlin/Native cannot pass WebKit's "allow without trying app links" policy, Swift can.
final class InAppWebViewLinkBridge: NSObject, WebViewLinkBridge {
    func wrap(delegate: any WKNavigationDelegate) -> any WKNavigationDelegate {
        InAppWebViewDelegate(delegate)
    }
}

/// Loads every navigation inside the WebView instead of handing a universal link to an installed app (after
/// Google's sign-in, www.youtube.com/signin opened the YouTube app and left the WebView blank). The value is
/// WebKit's _WKNavigationActionPolicyAllowWithoutTryingAppLink, declared in WKNavigationDelegatePrivate.h as
/// WKNavigationActionPolicyAllow + 2. Every other callback goes to the Kotlin delegate unchanged.
/// Nonisolated: `responds(to:)` and `forwardingTarget(for:)` override NSObject's nonisolated methods.
nonisolated final class InAppWebViewDelegate: NSObject {
    private let inner: any WKNavigationDelegate

    init(_ inner: any WKNavigationDelegate) {
        self.inner = inner
    }

    override func responds(to aSelector: Selector!) -> Bool {
        super.responds(to: aSelector) || inner.responds(to: aSelector)
    }

    override func forwardingTarget(for aSelector: Selector!) -> Any? {
        inner.responds(to: aSelector) ? inner : super.forwardingTarget(for: aSelector)
    }
}

extension InAppWebViewDelegate: WKNavigationDelegate {
    // The SDK declares the handler as main-actor; a plain closure type only "nearly matches" the requirement,
    // and an unmatched method is never exposed to Objective-C, so WebKit would not call it. The explicit
    // selector keeps it exposed either way.
    @objc(webView:decidePolicyForNavigationAction:decisionHandler:)
    @MainActor
    func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction,
                 decisionHandler: @escaping @MainActor (WKNavigationActionPolicy) -> Void) {
        decisionHandler(WKNavigationActionPolicy(rawValue: WKNavigationActionPolicy.allow.rawValue + 2) ?? .allow)
    }
}

@main
struct SimpMusicApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate
    @Environment(\.scenePhase) private var scenePhase

    init() {
        IosAppHooksKt.iosAppDidLaunch()
    }

    var body: some Scene {
        WindowGroup {
            ComposeRoot().ignoresSafeArea()
                .onOpenURL { IosDeepLinksKt.handleIosUrl(url: $0.absoluteString) }
        }
        .onChange(of: scenePhase) { phase in
            if phase == .active { IosAppHooksKt.iosAppDidBecomeActive() }
            if phase == .background { IosAppHooksKt.iosAppDidEnterBackground() }
        }
    }
}

struct ComposeRoot: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        let controller = MainViewControllerKt.MainViewController()
        #if DEBUG
        let arguments = ProcessInfo.processInfo.arguments
        if let index = arguments.firstIndex(of: "--playback-smoke-test"), index + 1 < arguments.count {
            IosPlaybackSmokeTestKt.startIosPlaybackSmokeTest(url: arguments[index + 1])
        }
        #endif
        // The first activation can come before Koin exists; ask again once it does.
        IosAppHooksKt.iosAppDidBecomeActive()
        return controller
    }
    func updateUIViewController(_ controller: UIViewController, context: Context) {}
}

/// Separates a whole song's vocals with HT-Demucs, in overlapping 7.8 s segments.
nonisolated final class HtDemucsTest: NSObject, IosVocalModelTest {
    func start(inputPath: String, outputPath: String, startChunk: Int32, report: IosVocalTestReport) {
        nonisolated(unsafe) let out = report
        Task.detached(priority: .userInitiated) {
            do {
                let name = "htdemucs_ft_vocals_fp16weights.onnx"
                let folder = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
                try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
                let model = folder.appendingPathComponent(name)
                if !FileManager.default.fileExists(atPath: model.path) {
                    out.report(text: "Downloading model (about 160 MB)...")
                    let url = URL(string: "https://huggingface.co/StemSplitio/htdemucs-ft-vocals-onnx/resolve/main/" + name)!
                    let (temp, response) = try await URLSession.shared.download(from: url)
                    guard (response as? HTTPURLResponse)?.statusCode == 200 else { throw URLError(.badServerResponse) }
                    try FileManager.default.moveItem(at: temp, to: model)
                }
                out.report(text: "Loading model...")
                let env = try ORTEnv(loggingLevel: .warning)
                let options = try ORTSessionOptions()
                try options.setIntraOpNumThreads(4)
                try options.setGraphOptimizationLevel(ORTGraphOptimizationLevel.none)
                let session = try ORTSession(env: env, modelPath: model.path, sessionOptions: options)
                let segment = 343_980, fade = segment / 4, stride = segment - fade
                let reader = try FileHandle(forReadingFrom: URL(fileURLWithPath: inputPath))
                defer { try? reader.close() }
                let frames = Int(try reader.seekToEnd()) / 4
                FileManager.default.createFile(atPath: outputPath, contents: nil)
                let writer = try FileHandle(forWritingTo: URL(fileURLWithPath: outputPath))
                defer { try? writer.close() }
                let data = NSMutableData(length: segment * 2 * MemoryLayout<Float>.size)!
                var sum = [[Float]](repeating: [Float](repeating: 0, count: segment), count: 2)
                var weight = [Float](repeating: 0, count: segment)
                let chunks = (frames + stride - 1) / stride
                for step in 0..<chunks {
                    out.report(text: "Separating vocals \(step + 1)/\(chunks)")
                    // Start where the listener is, then wrap round to do the beginning.
                    let chunk = (Int(startChunk) + step) % chunks
                    if chunk == 0 && step > 0 {
                        sum = [[Float]](repeating: [Float](repeating: 0, count: segment), count: 2)
                        weight = [Float](repeating: 0, count: segment)
                    }
                    try autoreleasepool {
                        let start = chunk * stride
                        let length = min(segment, frames - start)
                        try reader.seek(toOffset: UInt64(start * 4))
                        let bytes = try reader.read(upToCount: length * 4) ?? Data()
                        data.resetBytes(in: NSRange(location: 0, length: data.length))
                        let mix = data.mutableBytes.assumingMemoryBound(to: Float.self)
                        bytes.withUnsafeBytes { raw in
                            let pcm = raw.bindMemory(to: Int16.self)
                            for i in 0..<(pcm.count / 2) {
                                mix[i] = Float(pcm[i * 2]) / 32768
                                mix[segment + i] = Float(pcm[i * 2 + 1]) / 32768
                            }
                        }
                        let input = try ORTValue(tensorData: data, elementType: .float, shape: [1, 2, NSNumber(value: segment)])
                        let result = try session.run(withInputs: ["mix": input], outputNames: ["stems"], runOptions: nil)
                        let stemData = try result["stems"]!.tensorData()
                        let stems = stemData.mutableBytes.assumingMemoryBound(to: Float.self)
                        for i in 0..<length {
                            var w: Float = 1
                            if i < fade { w = Float(i) / Float(fade - 1) }
                            if i >= segment - fade { w = Float(segment - 1 - i) / Float(fade - 1) }
                            sum[0][i] += stems[6 * segment + i] * w
                            sum[1][i] += stems[7 * segment + i] * w
                            weight[i] += w
                        }
                        let ready = chunk == chunks - 1 ? length : stride
                        var samples = [Int16](repeating: 0, count: ready * 2)
                        for i in 0..<ready {
                            for c in 0..<2 {
                                let value = sum[c][i] / max(weight[i], 1e-8) * 32767
                                samples[i * 2 + c] = Int16(max(-32768, min(32767, value)))
                            }
                        }
                        try writer.write(contentsOf: samples.withUnsafeBufferPointer { Data(buffer: $0) })
                    }
                    for c in 0..<2 { sum[c] = Array(sum[c][stride...]) + [Float](repeating: 0, count: stride) }
                    weight = Array(weight[stride...]) + [Float](repeating: 0, count: stride)
                }
                try writer.synchronize()
                out.report(text: "DONE")
            } catch {
                out.report(text: "Failed: \(error.localizedDescription). Tap to retry")
            }
        }
    }
}
