import Foundation

public struct AuthTokensResponse: Codable, Sendable, Equatable {
    public let accessToken: String
    public let refreshToken: String
    public let expiresInSeconds: Int
    public let userId: String
    public let tenantId: String

    enum CodingKeys: String, CodingKey {
        case accessToken = "access_token"
        case refreshToken = "refresh_token"
        case expiresInSeconds = "expires_in_seconds"
        case userId = "user_id"
        case tenantId = "tenant_id"
    }
}

public struct InitUploadResponse: Codable, Sendable, Equatable {
    public let objectKey: String
    public let putUrl: String
    public let expiresInSeconds: Int

    enum CodingKeys: String, CodingKey {
        case objectKey = "object_key"
        case putUrl = "put_url"
        case expiresInSeconds = "expires_in_seconds"
    }
}

public enum BackendClientError: Error, Equatable {
    case invalidURL
    case httpStatus(Int)
}

/// Swift 6 `Sendable` `URLSession` client for RecapStudio Go Cloud Backend.
public struct BackendApiClient: Sendable {
    public let baseURL: URL

    public init(baseURL: URL) {
        self.baseURL = baseURL
    }

    public func makeCreateJobRequest(
        accessToken: String,
        idempotencyKey: String,
        projectId: String,
        ingestMode: IngestMode,
        proxyObjectKey: String,
        language: String,
        sourceDurationMs: Int64
    ) throws -> URLRequest {
        let endpoint = baseURL.appendingPathComponent("v1/jobs")
        var req = URLRequest(url: endpoint)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.setValue("Bearer \(accessToken)", forHTTPHeaderField: "Authorization")
        req.setValue(idempotencyKey, forHTTPHeaderField: "Idempotency-Key")

        let body: [String: Any] = [
            "project_id": projectId,
            "ingest_mode": ingestMode.rawValue,
            "proxy_object_key": proxyObjectKey,
            "language": language,
            "source_duration_ms": sourceDurationMs,
        ]
        req.httpBody = try JSONSerialization.data(withJSONObject: body)
        return req
    }

    public func initProxyUpload(accessToken: String, fileExtension: String) async throws -> InitUploadResponse {
        let endpoint = baseURL.appendingPathComponent("v1/uploads/multipart/init")
        var req = URLRequest(url: endpoint)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.setValue("Bearer \(accessToken)", forHTTPHeaderField: "Authorization")
        req.httpBody = try JSONSerialization.data(withJSONObject: ["extension": fileExtension])

        let (data, response) = try await URLSession.shared.data(for: req)
        if let http = response as? HTTPURLResponse, !(200...299).contains(http.statusCode) {
            throw BackendClientError.httpStatus(http.statusCode)
        }
        return try JSONDecoder().decode(InitUploadResponse.self, from: data)
    }
}
