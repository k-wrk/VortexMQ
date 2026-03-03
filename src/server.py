import tornado.ioloop
import tornado.web
import os

class MainHandler(tornado.web.RequestHandler):
    def get(self):
        items = ["Item 1", "Item 2", "Item 3"]
        self.render("index.html", title="VortexMQ", items=items)

def make_app():
    return tornado.web.Application([
			(r"/", MainHandler),
		], 
		debug=True, 
		static_path=os.path.join(os.path.dirname(__file__), "resources/static"),
        template_path=os.path.join(os.path.dirname(__file__), "resources/views")
	)

if __name__ == "__main__":
    app = make_app()
    app.listen(8888)
    print("Server running on http://localhost:8888")
    tornado.ioloop.IOLoop.current().start()