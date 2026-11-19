package app.freerouting.autoroute.pipeline;

import app.freerouting.board.facade.RoutingBoard;
import app.freerouting.core.RoutingJob;
import app.freerouting.core.RoutingJobState;
import app.freerouting.core.StoppableThread;
import app.freerouting.settings.RouterSettings;

/**
 * A fallback attempt that runs beside other attempts of the same job: it has its own board, router
 * settings and autorouter stop state, and writes its log to the job it belongs to. The routing
 * pipeline reads and replaces {@code job.board} and {@code job.routerSettings} and stops the
 * autorouter at the end of a pass loop; with one job per attempt, concurrent attempts do not see
 * each other's boards or stops.
 */
final class AttemptJob extends RoutingJob {

  private final RoutingJob parent;
  private final String label;

  AttemptJob(RoutingJob parent, RoutingBoard board, RouterSettings settings, String label) {
    super(parent.sessionId);
    this.parent = parent;
    this.label = label;
    this.shortName = parent.shortName;
    this.name = parent.name;
    this.startedAt = parent.startedAt;
    this.userId = parent.userId;
    this.input = parent.input;
    this.rules = parent.rules;
    this.kicadDesignRules = parent.kicadDesignRules;
    this.kicadBoardInfo = parent.kicadBoardInfo;
    this.hostCad = parent.hostCad;
    this.hostVersion = parent.hostVersion;
    this.timeoutAt = parent.timeoutAt;
    this.priority = parent.priority;
    this.stage = parent.stage;
    this.state = parent.state;
    this.board = board;
    this.routerSettings = settings;
    this.thread = new Stopper(parent);
  }

  @Override
  public void logInfo(String message) {
    parent.logInfo("[" + label + "] " + message);
  }

  @Override
  public void logDebug(String message) {
    parent.logDebug("[" + label + "] " + message);
  }

  @Override
  public void logWarning(String message) {
    parent.logWarning("[" + label + "] " + message);
  }

  @Override
  public void logError(String message, Throwable ex) {
    parent.logError("[" + label + "] " + message, ex);
  }

  /**
   * The stop state of one attempt: its own autorouter stop, plus every stop of the job (a request
   * to stop everything, a cancel, a timeout).
   */
  static final class Stopper extends StoppableThread {

    private final RoutingJob job;

    Stopper(RoutingJob job) {
      this.job = job;
    }

    @Override
    protected void threadAction() {
      // never started: only holds the stop state of an attempt
    }

    private boolean jobStopped() {
      return (job.thread != null && job.thread.isStopRequested())
          || job.state == RoutingJobState.TIMED_OUT
          || job.state == RoutingJobState.CANCELLED;
    }

    @Override
    public synchronized boolean isStopRequested() {
      return super.isStopRequested() || jobStopped();
    }

    @Override
    public synchronized boolean isStopAutoRouterRequested() {
      return super.isStopAutoRouterRequested() || jobStopped();
    }
  }
}
