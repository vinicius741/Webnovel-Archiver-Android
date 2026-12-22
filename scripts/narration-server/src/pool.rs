//! A fixed set of threads that several sentences share, one parallel loop ("pass") at a time each.

use std::collections::VecDeque;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex, MutexGuard};
use std::thread::JoinHandle;

type Body<S> = dyn Fn(usize, &mut S) + Sync;

/// One pass: [count] independent chunks, taken in order by whichever threads are free.
struct Pass<S> {
    /// Borrowed from [Pool::run]'s caller, which does not return before every chunk is finished.
    body: *const Body<S>,
    count: usize,
    next: AtomicUsize,
    left: AtomicUsize,
    failed: AtomicBool,
    finished: Mutex<bool>,
    wake: Condvar,
}

// SAFETY: `body` is Sync and outlives every use (see [Pool::run]); the rest is Sync by itself.
unsafe impl<S> Send for Pass<S> {}
unsafe impl<S> Sync for Pass<S> {}

struct Shared<S> {
    queue: Mutex<Queue<S>>,
    work: Condvar,
}

struct Queue<S> {
    passes: VecDeque<Arc<Pass<S>>>,
    closed: bool,
}

/// Threads with a scratch space [S] each.
pub struct Pool<S: 'static> {
    shared: Arc<Shared<S>>,
    threads: Vec<JoinHandle<()>>,
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

impl<S: 'static> Pool<S> {
    pub fn new(threads: usize, scratch: impl Fn() -> S + Send + Sync + 'static) -> Pool<S> {
        let shared = Arc::new(Shared { queue: Mutex::new(Queue { passes: VecDeque::new(), closed: false }), work: Condvar::new() });
        let scratch = Arc::new(scratch);
        let threads = (0..threads.max(1))
            .map(|_| {
                let (shared, scratch) = (shared.clone(), scratch.clone());
                std::thread::spawn(move || {
                    let mut own = scratch();
                    while let Some((pass, first)) = shared.next() {
                        pass.work(first, &mut own);
                    }
                })
            })
            .collect();
        Pool { shared, threads }
    }

    /// Runs `body(0..count)` on the pool's threads and returns when all are done. False if one panicked.
    #[must_use]
    pub fn run(&self, count: usize, body: &(dyn Fn(usize, &mut S) + Sync)) -> bool {
        if count == 0 {
            return true;
        }
        // SAFETY: only the lifetime changes. This function returns after `finished`, which is set when
        // every chunk has run, and no thread calls `body` once all chunks are taken.
        let body: *const Body<S> = unsafe { std::mem::transmute::<*const (dyn Fn(usize, &mut S) + Sync + '_), *const Body<S>>(body) };
        let pass = Arc::new(Pass {
            body,
            count,
            next: AtomicUsize::new(0),
            left: AtomicUsize::new(count),
            failed: AtomicBool::new(false),
            finished: Mutex::new(false),
            wake: Condvar::new(),
        });
        lock(&self.shared.queue).passes.push_back(pass.clone());
        if count == 1 {
            self.shared.work.notify_one();
        } else {
            self.shared.work.notify_all();
        }
        let mut finished = lock(&pass.finished);
        while !*finished {
            finished = pass.wake.wait(finished).unwrap_or_else(|poisoned| poisoned.into_inner());
        }
        !pass.failed.load(Ordering::Acquire)
    }
}

impl<S> Shared<S> {
    /// A pass with a chunk to do, and that chunk; waits for one. None when the pool closes.
    fn next(&self) -> Option<(Arc<Pass<S>>, usize)> {
        let mut queue = lock(&self.queue);
        loop {
            while let Some(pass) = queue.passes.front() {
                let index = pass.next.fetch_add(1, Ordering::Relaxed);
                if index < pass.count {
                    return Some((pass.clone(), index));
                }
                queue.passes.pop_front();
            }
            if queue.closed {
                return None;
            }
            queue = self.work.wait(queue).unwrap_or_else(|poisoned| poisoned.into_inner());
        }
    }
}

impl<S> Pass<S> {
    /// Does chunk [index], then more of this pass while there are any.
    fn work(&self, mut index: usize, scratch: &mut S) {
        while index < self.count {
            // SAFETY: a chunk is still unfinished, so [Pool::run] has not returned and body is alive.
            let body = unsafe { &*self.body };
            if catch_unwind(AssertUnwindSafe(|| body(index, scratch))).is_err() {
                self.failed.store(true, Ordering::Release);
            }
            if self.left.fetch_sub(1, Ordering::AcqRel) == 1 {
                *lock(&self.finished) = true;
                self.wake.notify_all();
            }
            index = self.next.fetch_add(1, Ordering::Relaxed);
        }
    }
}

impl<S: 'static> Drop for Pool<S> {
    fn drop(&mut self) {
        lock(&self.shared.queue).closed = true;
        self.shared.work.notify_all();
        for thread in self.threads.drain(..) {
            let _ = thread.join();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn passes_from_several_threads_run_every_chunk_once() {
        let pool = Pool::new(3, || 0u64);
        std::thread::scope(|scope| {
            for _ in 0..4 {
                scope.spawn(|| {
                    for count in [0, 1, 2, 57, 300] {
                        let seen: Vec<AtomicUsize> = (0..count).map(|_| AtomicUsize::new(0)).collect();
                        assert!(pool.run(count, &|index, own| {
                            *own += 1;
                            seen[index].fetch_add(1, Ordering::Relaxed);
                        }));
                        assert!(seen.iter().all(|n| n.load(Ordering::Relaxed) == 1));
                    }
                });
            }
        });
    }

    #[test]
    fn a_panic_fails_its_pass_only() {
        let pool = Pool::new(2, || ());
        assert!(!pool.run(10, &|index, _| assert_ne!(index, 4)));
        assert!(pool.run(10, &|_, _| {}));
    }
}
