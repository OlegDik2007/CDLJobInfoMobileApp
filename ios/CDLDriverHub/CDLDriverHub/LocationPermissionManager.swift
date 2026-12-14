import CoreLocation
import Foundation
import UIKit
import Security

final class LocationPermissionManager: NSObject, ObservableObject, CLLocationManagerDelegate {
    static let shared = LocationPermissionManager()

    private let manager = CLLocationManager()
    private let backgroundTrackingKey = "cdl_background_road_alerts_explicit_v2"
    private var previousLocation: CLLocation?
    private var requestedForegroundPosition = false

    @Published private(set) var authorizationStatus: CLAuthorizationStatus

    private override init() {
        authorizationStatus = manager.authorizationStatus
        super.init()
        manager.delegate = self
        manager.desiredAccuracy = kCLLocationAccuracyBest
    }

    func prepareLocationServices() {
        guard CLLocationManager.locationServicesEnabled() else { return }
        authorizationStatus = manager.authorizationStatus
        resumeBackgroundTrackingIfAuthorized()
        MobileDeviceApi.setPushEnabled(UserDefaults.standard.bool(forKey: backgroundTrackingKey) && manager.authorizationStatus == .authorizedAlways)
    }

    func requestForegroundLocation() {
        guard CLLocationManager.locationServicesEnabled() else { return }
        requestedForegroundPosition = true
        switch manager.authorizationStatus {
        case .notDetermined:
            manager.requestWhenInUseAuthorization()
        case .authorizedAlways, .authorizedWhenInUse:
            requestedForegroundPosition = false
            manager.requestLocation()
        case .denied, .restricted:
            requestedForegroundPosition = false
        @unknown default:
            break
        }
    }

    func stopRoadAlertTracking() {
        UserDefaults.standard.set(false, forKey: backgroundTrackingKey)
        manager.stopMonitoringSignificantLocationChanges()
        previousLocation = nil
        MobileDeviceApi.setPushEnabled(false)
    }

    func requestRoadAlertTracking() {
        guard CLLocationManager.locationServicesEnabled() else { return }

        UserDefaults.standard.set(true, forKey: backgroundTrackingKey)
        MobileDeviceApi.setPushEnabled(manager.authorizationStatus == .authorizedAlways)

        switch manager.authorizationStatus {
        case .notDetermined:
            manager.requestWhenInUseAuthorization()

        case .authorizedWhenInUse:
            manager.requestAlwaysAuthorization()

        case .authorizedAlways:
            startSignificantLocationTracking()
            manager.requestLocation()

        case .denied, .restricted:
            break

        @unknown default:
            break
        }
    }

    func resumeBackgroundTrackingIfAuthorized() {
        guard UserDefaults.standard.bool(forKey: backgroundTrackingKey) else { return }
        guard manager.authorizationStatus == .authorizedAlways else { return }
        startSignificantLocationTracking()
    }

    private func startSignificantLocationTracking() {
        guard CLLocationManager.significantLocationChangeMonitoringAvailable() else { return }
        manager.startMonitoringSignificantLocationChanges()
    }

    func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        authorizationStatus = manager.authorizationStatus
        if requestedForegroundPosition && (manager.authorizationStatus == .authorizedWhenInUse || manager.authorizationStatus == .authorizedAlways) {
            requestedForegroundPosition = false
            manager.requestLocation()
        }
        guard UserDefaults.standard.bool(forKey: backgroundTrackingKey) else {
            manager.stopMonitoringSignificantLocationChanges()
            return
        }
        if manager.authorizationStatus != .authorizedAlways {
            manager.stopMonitoringSignificantLocationChanges()
            MobileDeviceApi.setPushEnabled(false)
        }

        switch manager.authorizationStatus {
        case .authorizedWhenInUse:
            manager.requestAlwaysAuthorization()

        case .authorizedAlways:
            MobileDeviceApi.setPushEnabled(true)
            startSignificantLocationTracking()
            manager.requestLocation()

        default:
            break
        }
    }

    func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let location = locations.last else { return }

        var heading: Double?
        if location.course >= 0 {
            heading = location.course
        } else if let previousLocation {
            heading = previousLocation.bearing(to: location)
        }

        previousLocation = location
        guard UserDefaults.standard.bool(forKey: backgroundTrackingKey),
              manager.authorizationStatus == .authorizedAlways else { return }

        MobileDeviceApi.updateLocation(
            latitude: location.coordinate.latitude,
            longitude: location.coordinate.longitude,
            accuracyMeters: location.horizontalAccuracy >= 0 ? location.horizontalAccuracy : nil,
            heading: heading
        )
    }

    func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        print("Location update failed: \(error.localizedDescription)")
    }
}

private extension CLLocation {
    func bearing(to destination: CLLocation) -> Double {
        let lat1 = coordinate.latitude * .pi / 180
        let lon1 = coordinate.longitude * .pi / 180
        let lat2 = destination.coordinate.latitude * .pi / 180
        let lon2 = destination.coordinate.longitude * .pi / 180

        let y = sin(lon2 - lon1) * cos(lat2)
        let x = cos(lat1) * sin(lat2) -
            sin(lat1) * cos(lat2) * cos(lon2 - lon1)

        let degrees = atan2(y, x) * 180 / .pi
        return (degrees + 360).truncatingRemainder(dividingBy: 360)
    }
}

enum MobileDeviceApi {
    private static let baseURL = URL(string: "https://cdljob.info")!
    private static let fallbackDeviceIdKey = "cdl_ios_device_id"
    private static let pushTokenKey = "cdl_ios_push_token"
    private static let authV2Enabled = false // Enable only after migration and device QA.
    private static let authSession = URLSession(configuration: .ephemeral, delegate: NoRedirectDelegate(), delegateQueue: nil)
    private static let monitorKey = "cdl_background_road_alerts_explicit_v2"
    private static let authQueue = DispatchQueue(label: "cdl.device.auth.serial")
    private static var pending: [(path: String, body: [String: Any])] = []
    private static var inFlight = false
    private static var enrolledID: String?

    private static var deviceId: String {
        if let identifier = UIDevice.current.identifierForVendor?.uuidString {
            return "ios-\(identifier)"
        }

        if let stored = UserDefaults.standard.string(forKey: fallbackDeviceIdKey) {
            return stored
        }

        let value = "ios-\(UUID().uuidString)"
        UserDefaults.standard.set(value, forKey: fallbackDeviceIdKey)
        return value
    }

    private static var appVersion: String {
        Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "unknown"
    }

    private static var pushEnvironment: String {
        #if DEBUG
        return "development"
        #else
        return "production"
        #endif
    }

    static func registerPushToken(_ token: String) {
        UserDefaults.standard.set(token, forKey: pushTokenKey)
        setPushEnabled(UserDefaults.standard.bool(forKey: monitorKey) && LocationPermissionManager.shared.authorizationStatus == .authorizedAlways)
    }

    static func setPushEnabled(_ enabled: Bool) {
        guard let token = UserDefaults.standard.string(forKey: pushTokenKey) else { return }
        post(
            path: "/api/mobile-device-register",
            body: [
                "device_id": deviceId,
                "platform": "ios",
                "push_token": token,
                "push_environment": pushEnvironment,
                "app_version": appVersion,
                "enabled": enabled
            ]
        )
    }

    static func updateLocation(
        latitude: Double,
        longitude: Double,
        accuracyMeters: Double?,
        heading: Double?
    ) {
        var body: [String: Any] = [
            "device_id": deviceId,
            "platform": "ios",
            "latitude": latitude,
            "longitude": longitude,
            "app_version": appVersion,
            "enabled": true
        ]

        body["accuracy_meters"] = accuracyMeters ?? NSNull()
        body["heading"] = heading ?? NSNull()

        post(path: "/api/mobile-device-location", body: body)
    }

    private static func post(path: String, body: [String: Any]) {
        if authV2Enabled {
            authQueue.async {
                // Keep only the newest queued GPS heartbeat, never reorder control requests.
                if path == "/api/mobile-device-location" {
                    if pending.last?.path == path { pending.removeLast() }
                } else if body["enabled"] as? Bool == false {
                    pending.removeAll { $0.path == "/api/mobile-device-location" }
                }
                pending.append((path, body))
                drain()
            }
            return
        }
        guard let request = makeRequest(path: path, body: body, credential: nil) else { return }
        URLSession.shared.dataTask(with: request).resume()
    }

    // All queue state is accessed on authQueue. Only one authenticated request
    // chain runs at a time; a successful enrollment is reused in this process.
    private static func drain() {
        guard !inFlight, !pending.isEmpty else { return }
        let item = pending.removeFirst()
        inFlight = true
        do {
            let identity = try DeviceCredentials.loadOrCreate()
            if enrolledID == identity.installationId {
                sendAuthenticated(item, identity: identity)
                return
            }
            let enrollment: [String: Any] = ["installation_id": identity.installationId, "platform": "ios"]
            guard let request = makeRequest(path: "/api/mobile-device-enroll", body: enrollment, credential: identity.credential) else {
                finish()
                return
            }
            authSession.dataTask(with: request) { data, response, error in
                authQueue.async {
                    guard error == nil, let http = response as? HTTPURLResponse,
                          (200...299).contains(http.statusCode), let data,
                          let json = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
                          json["enrolled"] as? Bool == true else {
                        enrolledID = nil
                        finish()
                        return
                    }
                    enrolledID = identity.installationId
                    sendAuthenticated(item, identity: identity)
                }
            }.resume()
        } catch {
            enrolledID = nil
            print("Device credential unavailable")
            finish()
        }
    }

    private static func sendAuthenticated(_ item: (path: String, body: [String: Any]), identity: DeviceCredentials.Identity) {
        let optedIn = UserDefaults.standard.bool(forKey: monitorKey)
        if !optedIn && (item.path == "/api/mobile-device-location" || item.body["enabled"] as? Bool == true) {
            finish()
            return
        }
        var body = item.body
        body["device_id"] = identity.installationId
        guard let request = makeRequest(path: item.path, body: body, credential: identity.credential) else {
            finish()
            return
        }
        authSession.dataTask(with: request) { data, response, error in
            authQueue.async {
                let status = (response as? HTTPURLResponse)?.statusCode
                if status == 409 && item.path == "/api/mobile-device-register",
                   let data, let result = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
                   result["error"] as? String == "Push token registration conflict",
                   let legacyID = item.body["device_id"] as? String, let token = item.body["push_token"] as? String {
                    let migration: [String: Any] = ["action":"start","installation_id":identity.installationId,
                        "platform":"ios","legacy_device_id":legacyID,"push_token":token]
                    if let next = makeRequest(path: "/api/mobile-device-migrate", body: migration, credential: identity.credential) {
                        authSession.dataTask(with: next).resume()
                    }
                }
                if status == 401 { enrolledID = nil }
                if error != nil { print("Authenticated device request unavailable") }
                finish()
            }
        }.resume()
    }

    static func confirmMigration(_ userInfo: [AnyHashable: Any]) {
        guard authV2Enabled, let id = userInfo["installation_id"] as? String,
              let proof = userInfo["migration_proof"] as? String,
              proof.range(of: "^[a-f0-9]{64}$", options: .regularExpression) != nil else { return }
        authQueue.async {
            do {
                let identity = try DeviceCredentials.loadOrCreate()
                guard identity.installationId == id else { return }
                let body: [String: Any] = ["action":"confirm","installation_id":id,"platform":"ios","proof":proof]
                guard let request = makeRequest(path: "/api/mobile-device-migrate", body: body, credential: identity.credential) else { return }
                authSession.dataTask(with: request) { data, response, error in
                    guard error == nil, let http = response as? HTTPURLResponse, (200...299).contains(http.statusCode),
                          let data, let result = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
                          result["migrated"] as? Bool == true else { return }
                    DispatchQueue.main.async {
                        setPushEnabled(UserDefaults.standard.bool(forKey: monitorKey) &&
                            LocationPermissionManager.shared.authorizationStatus == .authorizedAlways)
                    }
                }.resume()
            } catch { print("Secure token migration unavailable") }
        }
    }

    private static func finish() {
        inFlight = false
        // Schedule instead of recursively draining a long sequence of skipped items.
        authQueue.async { drain() }
    }

    private static func makeRequest(path: String, body: [String: Any], credential: String?) -> URLRequest? {
        guard let url = URL(string: path, relativeTo: baseURL),
              let payload = try? JSONSerialization.data(withJSONObject: body) else { return nil }
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.timeoutInterval = 12
        request.httpBody = payload
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.setValue("CDLDriverHubIOS/" + appVersion, forHTTPHeaderField: "User-Agent")
        if let credential { request.setValue("Bearer " + credential, forHTTPHeaderField: "Authorization") }
        return request
    }
}


private final class NoRedirectDelegate: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

// Native-only credential storage. Not activated until server migration is ready.
enum DeviceCredentials {
    struct Identity: Codable {
        let installationId: String
        let credential: String
    }
    private static let service = "info.cdljob.driverhub.device-auth-v2"
    private static let lock = NSLock()

    private static func randomHex(_ count: Int) throws -> String {
        var bytes = [UInt8](repeating: 0, count: count)
        let status = bytes.withUnsafeMutableBytes { buffer in
            SecRandomCopyBytes(kSecRandomDefault, count, buffer.baseAddress!)
        }
        guard status == errSecSuccess else { throw NSError(domain: NSOSStatusErrorDomain, code: Int(status)) }
        return bytes.map { String(format: "%02x", $0) }.joined()
    }

    static func loadOrCreate() throws -> Identity {
        lock.lock()
        defer { lock.unlock() }
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: "installation"
        ]
        var read = query
        read[kSecReturnData as String] = true
        read[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(read as CFDictionary, &result)
        if status == errSecSuccess {
            guard let data = result as? Data else { throw NSError(domain: NSOSStatusErrorDomain, code: Int(errSecDecode)) }
            return try JSONDecoder().decode(Identity.self, from: data)
        }
        guard status == errSecItemNotFound else { throw NSError(domain: NSOSStatusErrorDomain, code: Int(status)) }
        let identity = try Identity(installationId: "v2-" + randomHex(16), credential: randomHex(32))
        var add = query
        add[kSecValueData as String] = try JSONEncoder().encode(identity)
        add[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        let added = SecItemAdd(add as CFDictionary, nil)
        guard added == errSecSuccess else { throw NSError(domain: NSOSStatusErrorDomain, code: Int(added)) }
        return identity
    }
}
