package io.github.jeongmu1.lineworks.auth;

public interface LineWorksTokenProvider {

    AccessToken getToken();

    void invalidate(AccessToken rejectedToken);
}
