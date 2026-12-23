import SwiftUI
import GLKit
import OpenGLES
import QuartzCore

// Shared with web/liquid.js. Only redraw during visible playback or a cover change.
struct Orb: UIViewRepresentable {
    let image: UIImage?
    let moving: Bool

    func makeCoordinator() -> Renderer { Renderer() }
    func makeUIView(context: Context) -> UIView {
        guard let gl = EAGLContext(api:.openGLES2) else {
            let fallback = UIImageView()
            fallback.contentMode = .scaleAspectFit
            return fallback
        }
        let view = GLKView(frame:.zero,context:gl)
        view.contentScaleFactor = 1.5
        view.isOpaque = true
        view.delegate = context.coordinator
        view.enableSetNeedsDisplay = true
        context.coordinator.setup(view)
        return view
    }
    func updateUIView(_ view: UIView, context: Context) {
        if let fallback = view as? UIImageView { fallback.image = image; return }
        context.coordinator.update(image,moving)
    }
    static func dismantleUIView(_ uiView: UIView, coordinator: Renderer) { coordinator.dispose() }

    @MainActor final class Renderer: NSObject, GLKViewDelegate {
        weak var view: GLKView?
        var program: GLuint = 0
        var buffer: GLuint = 0
        var texture: GLuint = 0
        var image: UIImage?
        var display: CADisplayLink?
        var tick: GLfloat = 1.4
        func setup(_ view: GLKView) {
            guard let path = Bundle.main.url(forResource:"liquid",withExtension:"frag"),
                  let source = try? String(contentsOf:path,encoding:.utf8) else { return }
            self.view = view
            EAGLContext.setCurrent(view.context)
            program = glCreateProgram()
            for (type,code) in [(GL_VERTEX_SHADER,"attribute vec2 p;void main(){gl_Position=vec4(p,0.,1.);}"),(GL_FRAGMENT_SHADER,source)] {
                let shader = glCreateShader(GLenum(type))
                code.withCString { text in
                    var ptr: UnsafePointer<GLchar>? = text
                    glShaderSource(shader,1,&ptr,nil)
                }
                glCompileShader(shader); glAttachShader(program,shader); glDeleteShader(shader)
            }
            glBindAttribLocation(program,0,"p")
            glLinkProgram(program)
            glUseProgram(program)
            let data: [GLfloat] = [-1,-1,3,-1,-1,3]
            glGenBuffers(1,&buffer); glBindBuffer(GLenum(GL_ARRAY_BUFFER),buffer)
            data.withUnsafeBytes { raw in glBufferData(GLenum(GL_ARRAY_BUFFER),raw.count,raw.baseAddress,GLenum(GL_STATIC_DRAW)) }
            glUniform1i(glGetUniformLocation(program,"artwork"),0)
        }
        func update(_ next: UIImage?, _ moving: Bool) {
            guard let view else { return }
            if image !== next {
                image = next
                EAGLContext.setCurrent(view.context)
                if texture != 0 { glDeleteTextures(1,&texture); texture = 0 }
                if let cg = next?.cgImage,
                   let pixels = CGContext(data:nil,width:512,height:512,bitsPerComponent:8,bytesPerRow:2048,
                                          space:CGColorSpaceCreateDeviceRGB(),bitmapInfo:CGImageAlphaInfo.premultipliedLast.rawValue) {
                    pixels.draw(cg,in:CGRect(x:0,y:0,width:512,height:512))
                    glGenTextures(1,&texture)
                    glBindTexture(GLenum(GL_TEXTURE_2D),texture)
                    glTexImage2D(GLenum(GL_TEXTURE_2D),0,GLint(GL_RGBA),512,512,0,GLenum(GL_RGBA),GLenum(GL_UNSIGNED_BYTE),pixels.data)
                    glGenerateMipmap(GLenum(GL_TEXTURE_2D))
                    glTexParameteri(GLenum(GL_TEXTURE_2D),GLenum(GL_TEXTURE_MIN_FILTER),GLint(GL_LINEAR_MIPMAP_LINEAR))
                    glTexParameteri(GLenum(GL_TEXTURE_2D),GLenum(GL_TEXTURE_WRAP_S),GLint(GL_CLAMP_TO_EDGE))
                    glTexParameteri(GLenum(GL_TEXTURE_2D),GLenum(GL_TEXTURE_WRAP_T),GLint(GL_CLAMP_TO_EDGE))
                }
                view.setNeedsDisplay()
            }
            if moving && display == nil {
                let link = CADisplayLink(target:self, selector:#selector(frame))
                link.preferredFramesPerSecond = 20; link.add(to:.main,forMode:.common); display = link
            } else if !moving { display?.invalidate(); display = nil }
        }
        @objc func frame() { tick += 0.05; view?.setNeedsDisplay() }
        func glkView(_ view: GLKView, drawIn rect: CGRect) {
            let w = GLfloat(view.drawableWidth), h = GLfloat(view.drawableHeight)
            guard h > 0 && w > 0 else { return }
            glUseProgram(program)
            glBindBuffer(GLenum(GL_ARRAY_BUFFER),buffer)
            glEnableVertexAttribArray(0)
            glVertexAttribPointer(0,2,GLenum(GL_FLOAT),GLboolean(GL_FALSE),0,nil)
            glActiveTexture(GLenum(GL_TEXTURE0))
            glBindTexture(GLenum(GL_TEXTURE_2D),texture)
            glUniform2f(glGetUniformLocation(program,"res"),w,h)
            glUniform3f(glGetUniformLocation(program,"focus"),0.5,0.495,0.367*min(1,w/h))
            glUniform1f(glGetUniformLocation(program,"artOpacity"),texture == 0 ? 0 : 1)
            glUniform1f(glGetUniformLocation(program,"tick"),tick)
            glUniform1f(glGetUniformLocation(program,"energy"),0.23+0.14*sin(tick*3))
            glDrawArrays(GLenum(GL_TRIANGLES),0,3)
        }
        func dispose() {
            display?.invalidate(); display = nil
            if let view { EAGLContext.setCurrent(view.context) }
            if texture != 0 { glDeleteTextures(1,&texture) }
            if buffer != 0 { glDeleteBuffers(1,&buffer) }
            if program != 0 { glDeleteProgram(program) }
            EAGLContext.setCurrent(nil)
        }
    }
}
