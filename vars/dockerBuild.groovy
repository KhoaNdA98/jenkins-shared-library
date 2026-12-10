#!/usr/bin/env groovy
/**
 * Build Docker image
 * 
 * @param config Pipeline configuration
 * @param pipelineConfig Computed pipeline configuration
 */
def call(Map config, Map pipelineConfig, Map envConfig = [:]) {
    def dockerfile = config.dockerfile ?: './Dockerfile'
    def buildContext = config.buildContext ?: '.'
    def platform = config.platform ?: 'linux/amd64'
    def useDirectPush = (pipelineConfig.useDirectPush == true)
    
    echo "Building Docker image: ${pipelineConfig.fullImageName}"
    echo "Dockerfile: ${dockerfile}"
    echo "Build context: ${buildContext}"
    echo "Platform: ${platform}"
    echo "Direct push: ${useDirectPush}"
    
    def buildArgsString = ''
    if (config.buildArgs) {
        config.buildArgs.each { key, value ->
            buildArgsString += " --build-arg ${key}=${value}"
        }
    }
    
    try {
        if (useDirectPush && envConfig?.requiresRegistryLogin) {
            def credentialsId = config.dockerCredentialsId ?: envConfig.dockerCredentialsId
            if (!credentialsId) {
                error "Docker registry requires login but no dockerCredentialsId provided. Specify dockerCredentialsId in your pipeline config."
            }
            
            withCredentials([usernamePassword(
                credentialsId: credentialsId,
                usernameVariable: 'DOCKER_USER',
                passwordVariable: 'DOCKER_PASS'
            )]) {
                def registryUrl = pipelineConfig.registry.split('/')[0]
                sh """
                    echo \$DOCKER_PASS | docker login ${registryUrl} -u \$DOCKER_USER --password-stdin
                """
                echo "✅ Logged in to registry: ${registryUrl}"
            }
        }
        
        def outputMode = useDirectPush ? '--push' : '--load'
        def tagArgs = "-t ${pipelineConfig.fullImageName}"
        if (useDirectPush && config.tagLatest == true) {
            tagArgs += " -t ${pipelineConfig.registry}/${pipelineConfig.imageName}:latest"
        }

        sh """
            docker buildx build \
                --platform ${platform} \
                ${outputMode} \
                ${tagArgs} \
                --build-arg BUILD_VERSION=${pipelineConfig.version} \
                --build-arg BUILD_NUMBER=${env.BUILD_NUMBER} \
                --build-arg BUILD_DATE=\$(date -u +'%Y-%m-%dT%H:%M:%SZ') \
                --build-arg GIT_COMMIT=\$(git rev-parse --short HEAD) \
                ${buildArgsString} \
                -f ${dockerfile} \
                ${buildContext}
        """

        if (useDirectPush) {
            echo "✅ Docker image built and pushed directly to registry"
        } else {
            echo "✅ Docker image built successfully"
            // Display image information
            sh "docker images ${pipelineConfig.fullImageName}"
        }
        
    } catch (Exception e) {
        error "Failed to build Docker image: ${e.message}"
    }
}
