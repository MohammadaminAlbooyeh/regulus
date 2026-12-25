# Recorded gateway responses

`litellm-model-info.json` is the unedited body of `GET /model/info` from a local LiteLLM proxy
1.115.1, recorded on 2026-12-25. The deployments are dummies and no model was called. The
response contains no API keys.

To record it again, save this as `config.yaml`:

```yaml
model_list:
  - model_name: uk-chat
    litellm_params:
      model: openai/llama-3.1-8b
      api_base: http://llm.uksouth.example.internal/v1
      api_key: dummy
  - model_name: uk-chat
    litellm_params:
      model: bedrock/anthropic.claude-3-sonnet-20240229-v1:0
      aws_region_name: us-east-1
  - model_name: bedrock-london
    litellm_params:
      model: bedrock/anthropic.claude-3-sonnet-20240229-v1:0
      aws_region_name: eu-west-2
  - model_name: vertex-london
    litellm_params:
      model: vertex_ai/gemini-1.5-pro
      vertex_project: dummy-project
      vertex_location: europe-west2
  - model_name: azure-uk
    litellm_params:
      model: azure/gpt-4o
      api_base: https://dummy-uksouth.openai.azure.com/
      api_version: "2024-02-01"
      api_key: dummy
  - model_name: local-unknown
    litellm_params:
      model: openai/llama-3.1-8b
      api_base: http://10.0.0.5:8000/v1
      api_key: dummy
general_settings:
  master_key: sk-local-recording-only
```

Then run:

```sh
pip install 'litellm[proxy]==1.115.1'
litellm --config config.yaml --host 127.0.0.1 --port 4177 &
curl -H 'Authorization: Bearer sk-local-recording-only' http://127.0.0.1:4177/model/info \
    -o litellm-model-info.json
```
