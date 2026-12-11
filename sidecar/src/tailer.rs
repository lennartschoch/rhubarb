use std::fs::File;
use std::io::{Read, Seek, SeekFrom};
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};

use anyhow::Result;

use crate::adapters::TranscriptParser;
use crate::protocol::{EmittedEvent, EventPayload, ResetReason};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PollOutcome {
    /// Normal incremental read (0 or more events).
    Read,
    /// File was truncated in place; reset emitted and replayed from offset 0.
    Truncated,
    /// File was rotated / replaced (dev/ino changed); reset emitted and replayed from offset 0.
    Rotated,
    /// File temporarily missing (e.g., mid-atomic-rename).
    Missing,
}

/// Incremental JSONL file tailer with zero panics on partial lines, bad UTF-8, truncation, or rotation.
pub struct JsonlTailer {
    path: PathBuf,
    tail_bytes: u64,
    offset: u64,
    dev_ino: Option<(u64, u64)>,
    pending: Vec<u8>,
    initialized: bool,
}

impl JsonlTailer {
    pub fn new(path: PathBuf, tail_bytes: u64) -> Self {
        Self {
            path,
            tail_bytes,
            offset: 0,
            dev_ino: None,
            pending: Vec::new(),
            initialized: false,
        }
    }

    pub fn path(&self) -> &Path {
        &self.path
    }

    /// Read any newly completed JSONL lines from disk and feed them through `parser`.
    /// On the first call, reads up to the last `tail_bytes` of the file (skipping the initial partial
    /// line if seeking mid-file). On subsequent calls, handles appends, in-place truncation, and
    /// atomic replacement / log rotation cleanly.
    pub fn poll(
        &mut self,
        parser: &mut dyn TranscriptParser,
        session_id: Option<&str>,
    ) -> Result<(PollOutcome, Vec<EmittedEvent>)> {
        let meta = match std::fs::metadata(&self.path) {
            Ok(m) => m,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                return Ok((PollOutcome::Missing, Vec::new()));
            }
            Err(e) => return Err(e.into()),
        };

        let cur_dev_ino = (meta.dev(), meta.ino());
        let file_len = meta.len();
        let mut events = Vec::new();
        let mut outcome = PollOutcome::Read;

        if !self.initialized {
            self.initialized = true;
            self.dev_ino = Some(cur_dev_ino);
            if self.tail_bytes > 0 && file_len > self.tail_bytes {
                self.offset = file_len - self.tail_bytes;
                let mut file = File::open(&self.path)?;
                file.seek(SeekFrom::Start(self.offset))?;
                // Discard the partial first line so parsing starts cleanly at the next '\n'.
                let mut buf = [0u8; 4096];
                let mut skipped = 0u64;
                loop {
                    let n = file.read(&mut buf)?;
                    if n == 0 {
                        self.offset = file_len;
                        return Ok((PollOutcome::Read, events));
                    }
                    if let Some(pos) = buf[..n].iter().position(|&b| b == b'\n') {
                        skipped += (pos + 1) as u64;
                        self.offset += skipped;
                        break;
                    }
                    skipped += n as u64;
                }
            } else {
                self.offset = 0;
            }
        } else if self.dev_ino != Some(cur_dev_ino) {
            outcome = PollOutcome::Rotated;
            self.dev_ino = Some(cur_dev_ino);
            self.offset = 0;
            self.pending.clear();
            parser.reset();
            events.push(EmittedEvent::new(
                None,
                EventPayload::Reset {
                    reason: ResetReason::Rotated,
                    session_id: session_id.map(ToString::to_string),
                },
            ));
        } else if file_len < self.offset {
            outcome = PollOutcome::Truncated;
            self.offset = 0;
            self.pending.clear();
            parser.reset();
            events.push(EmittedEvent::new(
                None,
                EventPayload::Reset {
                    reason: ResetReason::Truncated,
                    session_id: session_id.map(ToString::to_string),
                },
            ));
        }

        if file_len == self.offset {
            return Ok((outcome, events));
        }

        let mut file = File::open(&self.path)?;
        file.seek(SeekFrom::Start(self.offset))?;

        let mut chunk = [0u8; 64 * 1024];
        loop {
            let n = file.read(&mut chunk)?;
            if n == 0 {
                break;
            }
            self.offset += n as u64;
            self.pending.extend_from_slice(&chunk[..n]);
            self.drain_complete_lines(parser, &mut events);
        }

        Ok((outcome, events))
    }

    fn drain_complete_lines(
        &mut self,
        parser: &mut dyn TranscriptParser,
        events: &mut Vec<EmittedEvent>,
    ) {
        let Some(last_nl) = self.pending.iter().rposition(|&b| b == b'\n') else {
            return;
        };

        let remainder = self.pending.split_off(last_nl + 1);
        let complete = std::mem::replace(&mut self.pending, remainder);

        for raw_line in complete.split(|&b| b == b'\n') {
            let trimmed_bytes = match raw_line.last() {
                Some(&b'\r') => &raw_line[..raw_line.len() - 1],
                _ => raw_line,
            };
            if trimmed_bytes.is_empty() {
                continue;
            }
            let line = String::from_utf8_lossy(trimmed_bytes);
            let mut produced = parser.parse_line(line.trim());
            events.append(&mut produced);
        }
    }
}
