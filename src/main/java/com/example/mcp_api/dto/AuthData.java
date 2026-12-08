package com.example.mcp_api.dto;

public record AuthData(
    String token,
    String tokenHash,  // owner id for sms_callbacks: HMAC-SHA256 of the token (CallbackOwnerHash), VO-6436
    String fromNumber,
    String callerId,
    String apiDomain,
    String accountSid,
    String exotelPortalUrl,
    String authType  // "Basic" or "Bearer"
) {
    // Constructor for backward compatibility (defaults to Basic)
    public AuthData(String token, String tokenHash, String fromNumber, String callerId, 
                   String apiDomain, String accountSid, String exotelPortalUrl) {
        this(token, tokenHash, fromNumber, callerId, apiDomain, accountSid, exotelPortalUrl, "Basic");
    }
}