package gitflow;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.vcs.VcsException;
import com.intellij.openapi.vfs.VirtualFile;
import git4idea.config.GitConfigUtil;
import git4idea.repo.GitRepository;
import gitflow.ui.NotifyUtil;
import org.jetbrains.annotations.NotNull;

import java.util.Map;

/**
 *
 *
 * @author Opher Vishnia / opherv.com / opherv@gmail.com
 */

public class GitflowConfigUtil {

    // Old git-flow AVH config keys
    public static final String BRANCH_MASTER = "gitflow.branch.master";
    public static final String BRANCH_DEVELOP = "gitflow.branch.develop";
    public static final String PREFIX_FEATURE = "gitflow.prefix.feature";
    public static final String PREFIX_RELEASE = "gitflow.prefix.release";
    public static final String PREFIX_HOTFIX = "gitflow.prefix.hotfix";
    public static final String PREFIX_BUGFIX = "gitflow.prefix.bugfix";
    public static final String PREFIX_SUPPORT = "gitflow.prefix.support";
    public static final String PREFIX_VERSIONTAG = "gitflow.prefix.versiontag";

    // New git-flow-next config keys
    public static final String BRANCH_FEATURE_PREFIX = "gitflow.branch.feature.prefix";
    public static final String BRANCH_RELEASE_PREFIX = "gitflow.branch.release.prefix";
    public static final String BRANCH_HOTFIX_PREFIX = "gitflow.branch.hotfix.prefix";
    public static final String BRANCH_BUGFIX_PREFIX = "gitflow.branch.bugfix.prefix";
    public static final String BRANCH_SUPPORT_PREFIX = "gitflow.branch.support.prefix";

    /** Max time the EDT may wait for git config reads before keeping the previous values. */
    private static final long EDT_READ_TIMEOUT_SECONDS = 3;

    private static final Map<Project, Map<String, GitflowConfigUtil>> gitflowConfigUtilMap = new ConcurrentHashMap<>();

    Project project;
    GitRepository repo;
    public volatile String masterBranch;
    public volatile String developBranch;
    public volatile String featurePrefix;
    public volatile String releasePrefix;
    public volatile String hotfixPrefix;
    public volatile String bugfixPrefix;
    public volatile String supportPrefix;
    public volatile String versiontagPrefix;

    /**
     * Only the map bookkeeping is synchronized. The config is read (git commands) outside the lock: holding
     * the lock while git waits for the EDT, with the EDT blocked on this lock, would deadlock again.
     */
    public static GitflowConfigUtil getInstance(@NotNull Project project_, @NotNull GitRepository repo_)
    {
        String repoKey = repo_.getPresentableUrl();

        GitflowConfigUtil instance = getCached(project_, repoKey);
        if (instance != null) {
            return instance;
        }

        // reads the config - outside the lock
        GitflowConfigUtil created = new GitflowConfigUtil(project_, repo_);
        return putIfAbsent(project_, repo_, repoKey, created);
    }

    private static synchronized GitflowConfigUtil getCached(@NotNull Project project_, @NotNull String repoKey) {
        Map<String, GitflowConfigUtil> innerMap = gitflowConfigUtilMap.get(project_);
        return innerMap != null ? innerMap.get(repoKey) : null;
    }

    private static synchronized GitflowConfigUtil putIfAbsent(@NotNull Project project_, @NotNull GitRepository repo_,
                                                              @NotNull String repoKey, @NotNull GitflowConfigUtil created) {
        Map<String, GitflowConfigUtil> innerMap = gitflowConfigUtilMap.get(project_);
        if (innerMap == null) {
            Map<String, GitflowConfigUtil> newInnerMap = new ConcurrentHashMap<>();
            innerMap = newInnerMap;
            gitflowConfigUtilMap.put(project_, newInnerMap);
            //cleanup
            Disposer.register(project_, () -> gitflowConfigUtilMap.remove(project_));
        }

        GitflowConfigUtil existing = innerMap.putIfAbsent(repoKey, created);
        if (existing != null) {
            return existing; // another thread won the race
        }
        //cleanup
        Map<String, GitflowConfigUtil> finalInnerMap = innerMap;
        Disposer.register(repo_, () -> finalInnerMap.remove(repoKey));
        return created;
    }

    GitflowConfigUtil(Project project_, GitRepository repo_){
        project = project_;
        repo = repo_;

        update();
    }

    /**
     * Detects git-flow-next branch names by scanning all local branches.
     * Looks for branches with type=base in git config.
     * Uses the parent field to distinguish: production (no parent) vs develop (has parent).
     */
    private String[] detectGitflowNextBranches() {
        VirtualFile root = repo.getRoot();

        try {
            String developCandidate = null;
            String productionCandidate = null;

            // Get all local branches and check their git config
            java.util.Collection<git4idea.GitLocalBranch> localBranches = repo.getBranches().getLocalBranches();

            for (git4idea.GitLocalBranch branch : localBranches) {
                String branchName = branch.getName();
                String type = GitConfigUtil.getValue(project, root, "gitflow.branch." + branchName + ".type");

                if ("base".equals(type)) {
                    String parent = GitConfigUtil.getValue(project, root, "gitflow.branch." + branchName + ".parent");

                    if (parent == null || parent.isEmpty()) {
                        // This is production branch (no parent)
                        productionCandidate = branchName;
                    } else {
                        // This is develop branch (has parent)
                        developCandidate = branchName;
                        // Also get production from parent if not found yet
                        if (productionCandidate == null) {
                            productionCandidate = parent;
                        }
                    }
                }

                // If we found both, we can stop
                if (productionCandidate != null && developCandidate != null) {
                    break;
                }
            }

            return new String[]{productionCandidate, developCandidate};

        } catch (Exception e) {
            // On error, mark as not initialized
            return new String[]{null, null};
        }
    }

    /**
     * Re-reads the gitflow configuration of the repository.
     * <p>
     * Off the EDT the config is read directly. On the EDT the read is delegated to a pooled thread and
     * awaited with a timeout: git commands may need a read action / write-intent lock held by the EDT
     * (e.g. Python's PyVirtualEnvVcsCustomizer), so an unbounded wait would deadlock the IDE. On timeout
     * the previous values are kept (the background read still updates them once it finishes).
     */
    public void update(){
        if (!ApplicationManager.getApplication().isDispatchThread()) {
            readConfig();
            return;
        }

        Future<?> f = ApplicationManager.getApplication().executeOnPooledThread(this::readConfig);
        try {
            f.get(EDT_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            // keep the previous values; the pooled read keeps running and updates them when done
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            e.printStackTrace();
        }
    }

    private void readConfig() {
        VirtualFile root = repo.getRoot();

        try {
            // Try to detect git-flow-next branches first
            String[] gitflowNextBranches = detectGitflowNextBranches();
            String master = gitflowNextBranches[0];
            String develop = gitflowNextBranches[1];

            // If detection didn't find branches, try old AVH format
            if (master == null || develop == null) {
                master = GitConfigUtil.getValue(project, root, BRANCH_MASTER);
                develop = GitConfigUtil.getValue(project, root, BRANCH_DEVELOP);
            }

            // Prefixes: try old format first, then new format
            String feature = GitConfigUtil.getValue(project, root, PREFIX_FEATURE);
            if (feature == null) {
                feature = GitConfigUtil.getValue(project, root, BRANCH_FEATURE_PREFIX);
            }

            String release = GitConfigUtil.getValue(project, root, PREFIX_RELEASE);
            if (release == null) {
                release = GitConfigUtil.getValue(project, root, BRANCH_RELEASE_PREFIX);
            }

            String hotfix = GitConfigUtil.getValue(project, root, PREFIX_HOTFIX);
            if (hotfix == null) {
                hotfix = GitConfigUtil.getValue(project, root, BRANCH_HOTFIX_PREFIX);
            }

            String bugfix = GitConfigUtil.getValue(project, root, PREFIX_BUGFIX);
            if (bugfix == null) {
                bugfix = GitConfigUtil.getValue(project, root, BRANCH_BUGFIX_PREFIX);
            }

            String support = GitConfigUtil.getValue(project, root, PREFIX_SUPPORT);
            if (support == null) {
                support = GitConfigUtil.getValue(project, root, BRANCH_SUPPORT_PREFIX);
            }

            String versiontag = GitConfigUtil.getValue(project, root, PREFIX_VERSIONTAG);

            masterBranch = master;
            developBranch = develop;
            featurePrefix = feature;
            releasePrefix = release;
            hotfixPrefix = hotfix;
            bugfixPrefix = bugfix;
            supportPrefix = support;
            versiontagPrefix = versiontag;
        } catch (VcsException e) {
            NotifyUtil.notifyError(project, "Config error", e);
        }
    }


    public String getFeatureNameFromBranch(String branchName){
        return branchName.substring(branchName.indexOf(featurePrefix)+featurePrefix.length(),branchName.length());
    }

    public String getReleaseNameFromBranch(String branchName){
        return branchName.substring(branchName.indexOf(releasePrefix) + releasePrefix.length(), branchName.length());
    }

    public String getHotfixNameFromBranch(String branchName){
        return branchName.substring(branchName.indexOf(hotfixPrefix) + hotfixPrefix.length(), branchName.length());
    }

    public String getBugfixNameFromBranch(String branchName){
        return branchName.substring(branchName.indexOf(bugfixPrefix)+bugfixPrefix.length(),branchName.length());
    }

    public String getRemoteNameFromBranch(String branchName){
        return branchName.substring(0,branchName.indexOf("/"));
    }

    public void setMasterBranch(String branchName)
    {
        masterBranch = branchName;
        VirtualFile root = repo.getRoot();
        try {
            GitConfigUtil.setValue(project, root, BRANCH_MASTER, branchName);
        } catch (VcsException e) {
            NotifyUtil.notifyError(project, "Config error", e);
        }
    }

    public void setDevelopBranch(String branchName) {
        developBranch = branchName;
        VirtualFile root = repo.getRoot();
        try {
            GitConfigUtil.setValue(project, root, BRANCH_DEVELOP, branchName);
        } catch (VcsException e) {
            NotifyUtil.notifyError(project, "Config error", e);
        }
    }

    public void setReleasePrefix(String prefix) {
        releasePrefix = prefix;
        VirtualFile root = repo.getRoot();

        try {
            GitConfigUtil.setValue(project, root, PREFIX_RELEASE, prefix);
        } catch (VcsException e) {
            NotifyUtil.notifyError(project, "Config error", e);
        }
    }

    public void setFeaturePrefix(String prefix) {
        featurePrefix = prefix;
        VirtualFile root = repo.getRoot();

        try {
            GitConfigUtil.setValue(project, root, PREFIX_FEATURE, prefix);
        } catch (VcsException e) {
            NotifyUtil.notifyError(project, "Config error", e);
        }
    }

    public void setHotfixPrefix(String prefix) {
        hotfixPrefix = prefix;
        VirtualFile root = repo.getRoot();

        try {
            GitConfigUtil.setValue(project, root, PREFIX_HOTFIX, prefix);
        } catch (VcsException e) {
            NotifyUtil.notifyError(project, "Config error", e);
        }
    }

    public void setBugfixPrefix(String prefix) {
        bugfixPrefix = prefix;
        VirtualFile root = repo.getRoot();

        try {
            GitConfigUtil.setValue(project, root, PREFIX_BUGFIX, prefix);
        } catch (VcsException e) {
            NotifyUtil.notifyError(project, "Config error", e);
        }
    }

    public void setSupportPrefix(String prefix) {
        supportPrefix = prefix;
        VirtualFile root = repo.getRoot();

        try {
            GitConfigUtil.setValue(project, root, PREFIX_SUPPORT, prefix);
        } catch (VcsException e) {
            NotifyUtil.notifyError(project, "Config error", e);
        }
    }

    public void setVersionPrefix(String prefix) {
        versiontagPrefix = prefix;
        VirtualFile root = repo.getRoot();

        try {
            GitConfigUtil.setValue(project, root, PREFIX_VERSIONTAG, prefix);
        } catch (VcsException e) {
            NotifyUtil.notifyError(project, "Config error", e);
        }
    }

    // this still reads from config because it always runs from an action and never from the EDT
    public String getBaseBranch(String branchName){

        VirtualFile root = repo.getRoot();

        String baseBranch=null;
        try{
            baseBranch = GitConfigUtil.getValue(project, root, "gitflow.branch."+branchName+".base");
        }
        catch (VcsException e) {
            NotifyUtil.notifyError(project, "Config error", e);
        }

        return baseBranch;
    }
}
