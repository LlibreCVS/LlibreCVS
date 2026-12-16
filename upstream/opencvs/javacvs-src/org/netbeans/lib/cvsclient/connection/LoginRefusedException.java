package org.netbeans.lib.cvsclient.connection;

/**
 * LibreCVS upstream-patch: the pserver server refused the login with another answer than {@code I HATE YOU}, such as
 * {@code error 0 alice: no such user}; another user or password can help.
 */
public final class LoginRefusedException extends AuthenticationException {

  public LoginRefusedException(String message) {
    super(message);
  }
}
