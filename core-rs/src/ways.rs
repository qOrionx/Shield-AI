//! What works for an application whose protocol we cannot read. The first bytes of a game or a call cannot be sent
//! again through another server to see who answers, so the outcome of every connection is remembered instead: the next
//! one to the same place goes another way, and the way that got an answer where another did not becomes the first for
//! this application and port.

use std::collections::{HashMap, HashSet};

use tokio::time::{Duration, Instant};

const SILENT_FOR: Duration = Duration::from_secs(10 * 60);
const PROVEN_FOR: Duration = Duration::from_secs(6 * 3600);
const PLACES: usize = 1024;

/// Without a server.
pub const DIRECT: &str = "";

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct Place {
    pub app: String,
    pub host: String,
    pub port: u16,
    pub udp: bool,
}

struct Silence {
    way: String,
    at: Instant,
    /// One connection closed by the application itself a moment after it was opened says little, two say enough.
    sure: bool,
}

#[derive(Default)]
pub struct Ways {
    silent: HashMap<Place, Vec<Silence>>,
    proven: HashMap<(String, u16, bool), (String, Instant)>,
    met: HashSet<(String, u16)>,
}

impl Ways {
    /// The way that is known to work first, those that got no answer last, the one that failed longest ago before
    /// the others.
    pub fn order(&self, place: &Place, mut ways: Vec<String>) -> Vec<String> {
        let port = (place.app.clone(), place.port, place.udp);
        if let Some((proven, _)) = self.proven.get(&port).filter(|(_, at)| at.elapsed() < PROVEN_FOR) {
            if let Some(at) = ways.iter().position(|way| way == proven) {
                ways[..=at].rotate_right(1);
            }
        }
        ways.sort_by_key(|way| self.failed(place, way));
        ways
    }

    fn failed(&self, place: &Place, way: &str) -> Option<Instant> {
        let silences = self.silent.get(place)?;
        silences.iter().find(|s| s.way == way && s.sure && s.at.elapsed() < SILENT_FOR).map(|s| s.at)
    }

    /// True when the application comes to this port for the first time.
    pub fn meet(&mut self, place: &Place) -> bool {
        if self.met.len() >= PLACES {
            self.met.clear();
        }
        self.met.insert((place.app.clone(), place.port))
    }

    /// Whether one of the ways has not failed here yet.
    pub fn untried(&self, place: &Place, ways: &[String]) -> bool {
        ways.iter().any(|way| self.failed(place, way).is_none())
    }

    /// Something was sent and nothing came back.
    pub fn silent(&mut self, place: &Place, way: &str, sure: bool) {
        if self.silent.len() >= PLACES && !self.silent.contains_key(place) {
            self.silent.clear();
        }
        let silences = self.silent.entry(place.clone()).or_default();
        let before = silences.iter().position(|s| s.way == way).map(|at| silences.remove(at));
        let sure = sure || before.is_some_and(|s| s.at.elapsed() < SILENT_FOR);
        silences.push(Silence { way: way.to_owned(), at: Instant::now(), sure });
        let port = (place.app.clone(), place.port, place.udp);
        if sure && self.proven.get(&port).is_some_and(|(proven, _)| proven == way) {
            self.proven.remove(&port);
        }
    }

    pub fn answered(&mut self, place: &Place, way: &str) {
        let Some(silences) = self.silent.get_mut(place) else { return };
        silences.retain(|s| s.way != way && s.at.elapsed() < SILENT_FOR);
        if silences.iter().any(|s| s.sure) {
            if self.proven.len() >= PLACES {
                self.proven.clear();
            }
            self.proven.insert((place.app.clone(), place.port, place.udp), (way.to_owned(), Instant::now()));
        } else if silences.is_empty() {
            self.silent.remove(place);
        }
    }

    pub fn clear(&mut self) {
        *self = Self::default();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn place(host: &str) -> Place {
        Place { app: "game".into(), host: host.into(), port: 5999, udp: false }
    }

    fn order(ways: &Ways, host: &str) -> String {
        ways.order(&place(host), ["a", "b", "c"].map(String::from).to_vec()).concat()
    }

    #[tokio::test(start_paused = true)]
    async fn a_way_without_an_answer_goes_last_and_the_one_that_answers_first() {
        let mut ways = Ways::default();
        assert_eq!(order(&ways, "one"), "abc");
        ways.silent(&place("one"), "a", true);
        assert_eq!((order(&ways, "one"), order(&ways, "two")), ("bca".into(), "abc".into()));
        tokio::time::advance(Duration::from_secs(1)).await;
        ways.silent(&place("one"), "b", true);
        assert_eq!(order(&ways, "one"), "cab");
        // "c" answered where the others did not: other addresses of the game start with it.
        ways.answered(&place("one"), "c");
        assert_eq!((order(&ways, "one"), order(&ways, "two")), ("cab".into(), "cab".into()));
        // Every way has failed: the one that failed first is tried again.
        tokio::time::advance(Duration::from_secs(1)).await;
        ways.silent(&place("one"), "c", true);
        assert!(!ways.untried(&place("one"), &["a", "b", "c"].map(String::from)));
        assert_eq!((order(&ways, "one"), order(&ways, "two")), ("abc".into(), "abc".into()));
        tokio::time::advance(SILENT_FOR).await;
        assert!(ways.untried(&place("one"), &["a".to_owned()]));
    }

    #[tokio::test(start_paused = true)]
    async fn one_connection_closed_early_is_not_a_failure() {
        let mut ways = Ways::default();
        ways.silent(&place("one"), "a", false);
        assert_eq!(order(&ways, "one"), "abc");
        ways.silent(&place("one"), "a", false);
        assert_eq!(order(&ways, "one"), "bca");
        // An answer without a failure of another way proves nothing about the others.
        ways.answered(&place("two"), "b");
        assert_eq!(order(&ways, "two"), "abc");
    }
}
