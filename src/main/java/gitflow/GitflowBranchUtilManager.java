package gitflow;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import git4idea.GitUtil;
import git4idea.repo.GitRepository;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * This class maps repos to their corresponding branch utils
 * Note that the static class is used across projects.
 * The map is accessed from the EDT and from pooled threads, hence the concurrent map.
 */

public class GitflowBranchUtilManager {
    private static final Map<String, GitflowBranchUtil> repoBranchUtilMap = new ConcurrentHashMap<>();

    static public GitflowBranchUtil getBranchUtil(GitRepository repo){
        if (repo != null) {
            return repoBranchUtilMap.get(repo.getPresentableUrl());
        } else {
            return null;
        }
    }

    static public void setupBranchUtil(Project project, GitRepository repo){
        GitflowBranchUtil gitflowBranchUtil = new GitflowBranchUtil(project, repo);
        String repoKey = repo.getPresentableUrl();
        GitflowBranchUtil previous = repoBranchUtilMap.put(repoKey, gitflowBranchUtil);
        // clean up - register only once per repo, not on every refresh
        if (previous == null) {
            Disposer.register(repo, () -> repoBranchUtilMap.remove(repoKey));
        }
    }

    /**
     * Repopulates the branchUtils for each repo.
     * Runs git commands - must not be called on the EDT.
     * @param proj
     */
    static public void update(Project proj){
        List<GitRepository> gitRepositories = GitUtil.getRepositoryManager(proj).getRepositories();
        for (GitRepository repo : gitRepositories) {
            GitflowBranchUtilManager.setupBranchUtil(proj, repo);
        }
    }
}
