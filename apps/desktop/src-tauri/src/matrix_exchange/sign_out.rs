use super::{exchange_origin, secret_valid, Response, Result, PATH};
use crate::keychain::{MatrixSignOutIntent, ReplayState};
use serde::Deserialize;
use zeroize::Zeroizing;

pub(crate) enum Replay {
    Done,
    Pending(ReplayState, u64),
}

/// A matching realm and subject were verified before obtaining these credentials.
pub(crate) type SignOutGrant = (Zeroizing<String>, Option<String>);

pub(crate) fn replay(
    intent: &MatrixSignOutIntent,
    installation: &str,
    now: impl Fn() -> u64,
    grant: impl FnOnce() -> Result<Option<SignOutGrant>>,
    post: impl Fn(&str, Option<&str>, &str) -> Result<Response>,
) -> Result<Replay> {
    let started = now();
    if intent.retry_not_before > started {
        return Ok(Replay::Pending(intent.state, intent.retry_not_before));
    }
    let binding = &intent.binding;
    let state = match (intent.state, intent.access()) {
        (ReplayState::Logout, None) => ReplayState::SignOut,
        (state, _) => state,
    };
    if state == ReplayState::Unbound
        || matches!(state, ReplayState::RetryAfter(until) if started < until)
    {
        return Ok(Replay::Pending(state, 0));
    }
    let cooldown = |reply: &Response| now().saturating_add(reply.retry_after.unwrap_or(30).max(1));
    if state != ReplayState::Logout {
        match grant()? {
            Some((id, url))
                if secret_valid(&id)
                    && url
                        .as_deref()
                        .and_then(|url| exchange_origin(url, &binding.server))
                        .as_deref()
                        == Some(&binding.origin) =>
            {
                let body = Zeroizing::new(format!(r#"{{"installation_id":"{installation}"}}"#));
                let reply = post(
                    &format!("{}{PATH}/sign-out", binding.origin),
                    Some(&id),
                    &body,
                )?;
                match reply.status {
                    204 => return Ok(Replay::Done),
                    429 => return Ok(Replay::Pending(state, cooldown(&reply))),
                    503 if state == ReplayState::SignOut => {
                        return Ok(Replay::Pending(
                            ReplayState::RetryAfter(
                                now().saturating_add(reply.retry_after.unwrap_or(15)),
                            ),
                            0,
                        ));
                    }
                    300..=399 | 401 | 403 | 404 | 405 | 410 | 503 => {}
                    _ => return Ok(Replay::Pending(state, 0)),
                }
            }
            _ => {}
        }
        // Persist the downgrade before attempting logout, including when logout is unreachable.
        return Ok(Replay::Pending(
            if intent.access().is_some() {
                ReplayState::Logout
            } else {
                state
            },
            0,
        ));
    }
    let reply = post(
        &format!("{}/_matrix/client/v3/logout", binding.origin),
        intent.access(),
        "{}",
    )?;
    Ok(match reply.status {
        429 => Replay::Pending(state, cooldown(&reply)),
        _ if logout_done(&reply) => Replay::Done,
        _ => Replay::Pending(state, 0),
    })
}

fn logout_done(reply: &Response) -> bool {
    #[derive(Deserialize)]
    struct Refusal<'a> {
        errcode: &'a str,
        #[serde(default)]
        soft_logout: bool,
    }
    reply.status == 200
        || (reply.status == 401
            && !reply.oversized
            && serde_json::from_slice::<Refusal<'_>>(&reply.body)
                .is_ok_and(|value| value.errcode == "M_UNKNOWN_TOKEN" && !value.soft_logout))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::keychain::IntentBinding;
    use std::cell::Cell;

    const ORIGIN: &str = "https://api.chat.example.org";
    const INSTALLATION: &str = "fixture_installation";
    const ACCESS: &str = "expired_access_fixture";

    fn intent(state: ReplayState, access: bool) -> MatrixSignOutIntent {
        let mut intent = MatrixSignOutIntent::new(
            IntentBinding {
                subject: "alice".into(),
                server: "chat.example.org".into(),
                origin: ORIGIN.into(),
                tenant_id: None,
                fallback_device: None,
            },
            state,
        );
        if access {
            intent.set_access(ACCESS).unwrap();
        }
        intent
    }

    fn reply(status: u16, body: &str, retry_after: Option<u64>) -> Response {
        Response {
            status,
            body: Zeroizing::new(body.as_bytes().into()),
            retry_after,
            oversized: false,
        }
    }

    fn grant(n: usize, origin: &str) -> Option<SignOutGrant> {
        Some((
            Zeroizing::new(format!("identity_fixture_{n}")),
            Some(format!("{origin}{PATH}")),
        ))
    }

    #[test]
    fn expired_logout_requires_confirmation_without_soft_logout() {
        for (status, body, done) in [
            (200, "{}", true),
            (401, r#"{"errcode":"M_UNKNOWN_TOKEN"}"#, true),
            (
                401,
                r#"{"errcode":"M_UNKNOWN_TOKEN","soft_logout":false}"#,
                true,
            ),
            (
                401,
                r#"{"errcode":"M_UNKNOWN_TOKEN","soft_logout":true}"#,
                false,
            ),
            (401, r#"{"errcode":"M_FORBIDDEN"}"#, false),
            (503, "{}", false),
        ] {
            let outcome = replay(
                &intent(ReplayState::Logout, true),
                INSTALLATION,
                || 25 * 3600,
                || panic!("direct logout uses the stored access credential"),
                |url, bearer, _| {
                    assert_eq!(url, format!("{ORIGIN}/_matrix/client/v3/logout"));
                    assert_eq!(bearer, Some(ACCESS));
                    Ok(reply(status, body, None))
                },
            )
            .unwrap();
            assert_eq!(matches!(outcome, Replay::Done), done);
        }
    }

    #[test]
    fn sign_out_waits_once_then_downgrades_only_on_an_endpoint_reply() {
        let tries = Cell::new(0);
        let post = |url: &str, bearer: Option<&str>, body: &str| {
            assert_eq!(url, format!("{ORIGIN}{PATH}/sign-out"));
            let expected = Zeroizing::new(format!("identity_fixture_{}", tries.get()));
            assert_eq!(bearer, Some(expected.as_str()));
            assert!(body.contains(INSTALLATION));
            Ok(reply(503, "{}", Some(45)))
        };
        let attempt = || {
            let n = tries.get();
            tries.set(n + 1);
            Ok(grant(n + 1, ORIGIN))
        };
        let mut row = intent(ReplayState::SignOut, true);
        let Replay::Pending(retry, 0) = replay(&row, INSTALLATION, || 100, attempt, post).unwrap()
        else {
            panic!("first answer schedules the retry")
        };
        assert!(matches!(retry, ReplayState::RetryAfter(145)));
        row.state = retry;
        assert!(matches!(
            replay(&row, INSTALLATION, || 144, || panic!("too soon"), post),
            Ok(Replay::Pending(ReplayState::RetryAfter(145), 0))
        ));
        assert!(matches!(
            replay(&row, INSTALLATION, || 145, attempt, post),
            Ok(Replay::Pending(ReplayState::Logout, 0))
        ));
        assert_eq!(tries.get(), 2);

        for state in [ReplayState::SignOut, ReplayState::RetryAfter(145)] {
            row.state = state;
            assert!(matches!(
                replay(
                    &row,
                    INSTALLATION,
                    || 160,
                    || Ok(grant(1, ORIGIN)),
                    |_, _, _| Err("matrix_unreachable")
                ),
                Err("matrix_unreachable")
            ));
            assert!(row.state == state);
        }
    }

    #[test]
    fn different_origin_and_missing_identity_cannot_complete_tokenless_intent() {
        let row = intent(ReplayState::SignOut, false);
        assert!(matches!(
            replay(
                &row,
                INSTALLATION,
                || 1,
                || Ok(None),
                |_, _, _| panic!("unmatched account")
            ),
            Ok(Replay::Pending(ReplayState::SignOut, 0))
        ));
        assert!(matches!(
            replay(
                &row,
                INSTALLATION,
                || 1,
                || Ok(grant(1, "https://other.chat.example.org")),
                |_, _, _| panic!("Core announced a different origin")
            ),
            Ok(Replay::Pending(ReplayState::SignOut, 0))
        ));
        assert!(matches!(
            replay(
                &row,
                INSTALLATION,
                || 1,
                || Ok(Some((Zeroizing::new("identity_fixture".into()), None))),
                |_, _, _| panic!("Core withdrew the exchange address")
            ),
            Ok(Replay::Pending(ReplayState::SignOut, 0))
        ));
        for status in [302, 401, 403, 404, 405, 410, 503] {
            assert!(matches!(
                replay(
                    &row,
                    INSTALLATION,
                    || 1,
                    || Ok(grant(1, ORIGIN)),
                    |_, _, _| Ok(reply(status, "", None))
                ),
                Ok(Replay::Pending(
                    ReplayState::SignOut | ReplayState::RetryAfter(16),
                    0
                ))
            ));
        }
        assert!(matches!(
            replay(
                &row,
                INSTALLATION,
                || 1,
                || Ok(grant(1, ORIGIN)),
                |_, _, _| Ok(reply(204, "", None))
            ),
            Ok(Replay::Done)
        ));
    }

    #[test]
    fn rate_limits_both_sign_out_steps_without_retrying_early() {
        for state in [ReplayState::SignOut, ReplayState::Logout] {
            let mut row = intent(state, state == ReplayState::Logout);
            let get_grant = || {
                assert!(state == ReplayState::SignOut);
                Ok(grant(1, ORIGIN))
            };
            let Replay::Pending(next, until) = replay(
                &row,
                INSTALLATION,
                || 100,
                get_grant,
                |_, _, _| Ok(reply(429, "", Some(120))),
            )
            .unwrap() else {
                panic!("expected rate limit")
            };
            assert!(next == state);
            assert_eq!(until, 220);
            row.retry_not_before = until;
            assert!(matches!(
                replay(&row, INSTALLATION, || 219, || panic!("early grant lookup"), |_, _, _| panic!("early POST")),
                Ok(Replay::Pending(next, 220)) if next == state
            ));
            assert!(matches!(
                replay(
                    &row,
                    INSTALLATION,
                    || 220,
                    get_grant,
                    |_, _, _| Ok(reply(
                        if state == ReplayState::SignOut {
                            204
                        } else {
                            200
                        },
                        "",
                        None
                    ))
                ),
                Ok(Replay::Done)
            ));
        }
    }

    #[test]
    fn rate_limit_does_not_reset_the_single_unavailable_retry() {
        let mut row = intent(ReplayState::SignOut, true);
        for (now, status, expected_state, expected_deadline) in [
            (100, 503, ReplayState::RetryAfter(115), 0),
            (115, 429, ReplayState::RetryAfter(115), 145),
            (145, 503, ReplayState::Logout, 0),
        ] {
            let Replay::Pending(state, deadline) = replay(
                &row,
                INSTALLATION,
                || now,
                || Ok(grant(1, ORIGIN)),
                |_, _, _| Ok(reply(status, "", None)),
            )
            .unwrap() else {
                panic!("expected pending sign-out")
            };
            assert!(state == expected_state);
            assert_eq!(deadline, expected_deadline);
            row.state = state;
            row.retry_not_before = deadline;
        }
    }
}
