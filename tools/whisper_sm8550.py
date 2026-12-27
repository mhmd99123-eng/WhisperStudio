"""Build the optional Turbo encoder, split to stay below flatbuffer limits."""
import sys, pathlib, os, subprocess, shutil, hashlib
P=pathlib.Path
os.environ['TF_CPP_MIN_LOG_LEVEL']='2'
if len(sys.argv)==1:
    subprocess.check_call([sys.executable,'-m','pip','install','-q','ai-edge-litert-sdk-qualcomm==2.3.0'])
    from huggingface_hub import hf_hub_download
    os.environ['HF_HUB_DISABLE_XET']='1'
    path=hf_hub_download('openai/whisper-large-v3-turbo','model.safetensors')
    P('out').mkdir(exist_ok=True)
    for i in range(8):
        subprocess.check_call([sys.executable,'-u',__file__,'export',str(i),path])
        subprocess.check_call([sys.executable,'-u',__file__,'compile',str(i)])
    sys.exit()
i=int(sys.argv[2])
if sys.argv[1]=='compile':
    from ai_edge_litert.aot.vendors.qualcomm import target
    from ai_edge_litert.aot import aot_compile
    shutil.rmtree('build-npu',ignore_errors=True)
    dst=P('build-npu'); dst.mkdir()
    def compile_stage():
        return aot_compile.aot_compile('part.tflite',output_dir=str(dst),target=[target.Target(target.SocModel.SM8550)],keep_going=False)
    try:
        r=compile_stage()
    except Exception:
        for log in P('/tmp').glob('tmp*.error'):
            print(log.read_text(errors='replace')[-3800:])
        raise
    r.export(str(dst))
    print(list(dst.rglob('*'))[:20])
    outputs=list(dst.glob('model_Qualcomm_SM8550.tflite'))
    assert len(outputs)==1,outputs
    model=outputs[0]
    from ai_edge_litert import schema_py_generated as fb
    buf=model.read_bytes()
    m=fb.Model.GetRootAsModel(buf,0)
    codes=[m.OperatorCodes(k).CustomCode() for k in range(m.OperatorCodesLength())]
    print('operators',codes,'count',m.Subgraphs(0).OperatorsLength())
    assert any(c for c in codes), 'No compiled operations'
    sig=m.SignatureDefs(0)
    print('io',sig.SignatureKey(),sig.Inputs(0).Name(),sig.Outputs(0).Name())
    print('SHA',i,hashlib.sha256(buf).hexdigest(),len(buf))
    shutil.copyfile(model,f'out/turbo{i}.tflite')
    sys.exit()
import tensorflow as tf, numpy as np
from safetensors import safe_open
weights=safe_open(sys.argv[3],framework='np')
def w(key):
    return tf.constant(weights.get_tensor('model.encoder.'+key).astype(np.float32))
def norm(x,k):
    mu,var=tf.nn.moments(x,[-1],keepdims=True)
    return (x-mu)*tf.math.rsqrt(var+1e-5)*w(k+'.weight')+w(k+'.bias')
def linear(x,k,bias=True):
    y=tf.linalg.matmul(x,w(k+'.weight'),transpose_b=True)
    return y+w(k+'.bias') if bias else y
class Encoder(tf.Module):
 @tf.function(input_signature=[tf.TensorSpec([1,128,3000] if i==0 else [1,1500,1280],tf.float32,name='features')],autograph=False)
 def encode(self,features):
    x=features
    if i==0:
        x=tf.transpose(x,[0,2,1])
        for n in (1,2):
            k='conv'+str(n)
            x=tf.nn.conv1d(tf.pad(x,[[0,0],[1,1],[0,0]]),tf.transpose(w(k+'.weight'),[2,1,0]),n,'VALID')
            x=tf.nn.gelu(x+w(k+'.bias'),approximate=True)
        x=x+w('embed_positions.weight')
    for j in range(i*4,i*4+4):
        k=f'layers.{j}.'
        y=norm(x,k+'self_attn_layer_norm')
        def proj(p):
            return tf.transpose(tf.reshape(linear(y,k+'self_attn.'+p+'_proj',p!='k'),[1,1500,20,64]),[0,2,1,3])
        q,key,v=proj('q'),proj('k'),proj('v')
        scores=tf.nn.softmax(tf.matmul(q*0.125,key,transpose_b=True))
        z=tf.reshape(tf.transpose(tf.matmul(scores,v),[0,2,1,3]),[1,1500,1280])
        x=x+linear(z,k+'self_attn.out_proj')
        x=x+linear(tf.nn.gelu(linear(norm(x,k+'final_layer_norm'),k+'fc1'),approximate=True),k+'fc2')
    return {'enc':norm(x,'layer_norm') if i==7 else x}
model=Encoder()
conv=tf.lite.TFLiteConverter.from_concrete_functions([model.encode.get_concrete_function()],model)

P('part.tflite').write_bytes(conv.convert())
print('exported',i)
