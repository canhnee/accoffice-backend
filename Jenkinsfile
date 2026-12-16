pipeline {
    agent any

    environment {
        APP_NAME       = 'accoffice-be'
        DOCKER_IMAGE   = "kiakitakk/${APP_NAME}"
        KUSTOMIZE_FILE = 'apps/acc-office/backend/overlays/sit/kustomization.yaml'
        DOCKER_CRED_ID = 'docker-hub-kiakitakk'
        GITOPS_CRED_ID = 'gitlab-token'
        GITOPS_BRANCH  = 'main'
    }

    stages {
        stage('Checkout') {
            steps { checkout scm }
        }

        stage('Build Docker Image') {
            steps {
                script {
                    def branchName = (env.BRANCH_NAME ?: 'main').replaceAll('/', '-')
                    env.IMAGE_TAG = "${branchName}-${env.BUILD_NUMBER}"
                    sh "docker build -t ${DOCKER_IMAGE}:${env.IMAGE_TAG} ."
                }
            }
        }

        stage('Push to Docker Hub') {
            steps {
                withCredentials([usernamePassword(
                    credentialsId: DOCKER_CRED_ID,
                    usernameVariable: 'DOCKER_USER',
                    passwordVariable: 'DOCKER_PASS'
                )]) {
                    sh """
                        echo "\$DOCKER_PASS" | docker login -u "\$DOCKER_USER" --password-stdin
                        docker push ${DOCKER_IMAGE}:${env.IMAGE_TAG}
                        docker logout
                    """
                }
            }
        }

        stage('Update GitOps') {
            steps {
                withCredentials([usernamePassword(
                    credentialsId: GITOPS_CRED_ID,
                    usernameVariable: 'GIT_USER',
                    passwordVariable: 'GIT_TOKEN'
                )]) {
                    sh '''
                        rm -rf gitops-tmp git-askpass.sh
                        printf '#!/bin/sh\ncase "$1" in\n  *Username*) echo "$GIT_USER" ;;\n  *) echo "$GIT_TOKEN" ;;\nesac\n' > git-askpass.sh
                        chmod +x git-askpass.sh
                        GIT_ASKPASS="$PWD/git-askpass.sh" git clone https://git.dnt.group/k8s/k8s-gitops.git gitops-tmp
                        cd gitops-tmp
                        yq e ".images[0].newTag = \\"$IMAGE_TAG\\"" -i "$KUSTOMIZE_FILE"
                        git config user.email "jenkins@phuchoangmai.xyz"
                        git config user.name "Jenkins CI"
                        git add "$KUSTOMIZE_FILE"
                        git diff --cached --quiet || git commit -m "ci: update $APP_NAME to $IMAGE_TAG"
                        GIT_ASKPASS="$PWD/../git-askpass.sh" git push origin "$GITOPS_BRANCH"
                        cd ..
                        rm -rf gitops-tmp git-askpass.sh
                    '''
                }
            }
        }
    }

    post {
        success {
            echo "✅ Build thành công: ${DOCKER_IMAGE}:${env.IMAGE_TAG}"
            echo "⏳ ArgoCD sẽ tự Sync trong vài phút..."
        }
        failure { echo "❌ Build thất bại! Xem log ở trên." }
        always  { sh "docker rmi ${DOCKER_IMAGE}:${env.IMAGE_TAG} || true" }
    }
}
